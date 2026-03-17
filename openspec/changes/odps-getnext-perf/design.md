# OdpsSplitScanner getNext() 性能优化设计

## 1. 问题分析

### 1.1 当前实现的数据流

```
ODPS Arrow Vector (off-heap)
       │
       ▼  getData() — 逐值提取, 拆箱为 Java Object
   Java Object (heap)
       │
       ▼  new OdpsColumnValue(...) — 每个非null值创建包装对象
  OdpsColumnValue (heap)
       │
       ▼  appendValue() — switch 类型分发 + 再次拆箱
  OffHeapColumnVector (off-heap)
```

### 1.2 性能瓶颈

**瓶颈 1：逐值数据提取（Row-by-Row extraction）**

`getNext()` 中通过双重循环 (列 × 行)，对每个值调用 `OdpsTypeUtils.getData()`，
该方法每次调用都经历：Arrow Accessor → isNullAt 检查 → 类型强转 → 返回 Java Object（装箱）。

**瓶颈 2：每值创建 OdpsColumnValue 包装对象**

```java
new OdpsColumnValue(data, requireColumns[fieldIndex].getTypeInfo(), timezone)
```

假设一个 batch 4096 行 × 10 列 = 40960 次 `new OdpsColumnValue`，带来巨大 GC 压力。

**瓶颈 3：appendValue() 的多层分发开销**

每个值经过 `OffHeapColumnVector.appendValue()` 中的 switch-case 分发，
再调用具体的 `appendInt`/`appendLong` 等方法，每次包含：
- `reserve()` 容量检查
- 类型级别的 switch 分发
- 逐个内存写入（Platform.putInt 等）

**瓶颈 4：重复内存分配**

`ConnectorScanner.getNextOffHeapChunk()` 每次调用都创建新的 `OffHeapTable`，分配所有列向量内存。

---

## 2. Arrow 与 OffHeapColumnVector 内存格式对比

### 2.1 完整格式对照表

| 类型 | Arrow 格式 | OffHeap 格式 | 能否直接 copy |
|------|-----------|-------------|--------------|
| **TINYINT** | int8[] 连续数组 | int8[] 连续数组, 1字节/值 | ✅ 完全一致 |
| **SMALLINT** | int16[] 连续数组, LE | int16[] 连续数组, LE | ✅ 完全一致 |
| **INT** | int32[] 连续数组, LE | int32[] 连续数组, LE | ✅ 完全一致 |
| **BIGINT** | int64[] 连续数组, LE | int64[] 连续数组, LE | ✅ 完全一致 |
| **FLOAT** | float32[] 连续数组 | float32[] 连续数组 | ✅ 完全一致 |
| **DOUBLE** | float64[] 连续数组 | float64[] 连续数组 | ✅ 完全一致 |
| **BOOLEAN** | bit-packed, 1bit/值 | byte[], 1字节/值 (0/1) | ❌ 需展开 |
| **DATE** | int32 epoch_days | int32 Julian Date | ❌ 需转换 |
| **DATETIME** | int64 epoch_time | int64 Julian<<40 \| micros | ❌ 需转换 |
| **DECIMAL128** | 16字节 LE 二补码 | 16字节 LE 二补码 | ✅ 完全一致 |
| **DECIMAL64** | 16字节 LE (Arrow Decimal128) | 8字节 LE | ❌ 宽度不同 |
| **STRING/VARCHAR** | offset(int32[n+1]) + data(byte[]) | offset(int32[n+1]) + child byte[] | ✅ 可直接 copy |
| **CHAR** | 同 VARCHAR | 同 STRING, 但需 trim 尾部空格 | ❌ 需处理 |
| **BINARY** | offset(int32[n+1]) + data(byte[]) | offset(int32[n+1]) + child byte[] | ✅ 可直接 copy |
| **ARRAY/MAP/STRUCT** | 嵌套结构 | 嵌套结构 | ❌ 需递归 |

### 2.2 Null 表示差异

```
Arrow Validity Bitmap:   bit-packed, 1=valid(非null), 0=null
                         1 byte 存 8 行, LSB first
                         例: byte=0b11011001 → row0=valid,row1=null,row2=null,row3=valid,...

OffHeap Null Indicator:  byte[], 1=null, 0=valid(非null)
                         1 byte 存 1 行
                         例: [0,1,1,0,...] → row0=valid,row1=null,row2=null,row3=valid,...
```

**结论：语义取反 + 格式不同，所有类型的 null 都需要转换，但可以高效批量完成。**

### 2.3 可直接 copy 的关键证据

以 INT 类型为例：

```
Arrow IntVector (4096 行):
  validityBuffer:  512 bytes (4096 bits)
  dataBuffer:      16384 bytes (4096 × 4 bytes), 起始地址 = buf.memoryAddress()
  
  内存布局: [v0:4B][v1:4B][v2:4B]...[v4095:4B]

OffHeapColumnVector (INT, capacity=4096):
  nulls:  4096 bytes, 起始地址 = nullsNativeAddress()
  data:   16384 bytes (4096 × 4 bytes), 起始地址 = valuesNativeAddress()
  
  内存布局: [v0:4B][v1:4B][v2:4B]...[v4095:4B]
```

**数据区完全一致！** 可以用一次 `Platform.copyMemory` 完成整列拷贝。

以 STRING 类型为例：

```
Arrow VarCharVector (N 行):
  validityBuffer:  ceil(N/8) bytes
  offsetBuffer:    (N+1) × 4 bytes, int32[], 单调递增
                   offset[0]=0, offset[i+1]-offset[i]=第i个字符串的长度
  dataBuffer:      连续 byte[], 所有字符串拼接

OffHeapColumnVector (isByteStorageType):
  nulls:         N bytes
  offsetData:    (N+1) × 4 bytes, int32[], 单调递增
                 offset[0]=0, offset[i+1]-offset[i]=第i个字符串的长度
  childColumns[0].data:  连续 byte[], 所有字符串拼接
```

**Offset 格式一致，数据区格式一致！** 可以分别 copy offset 和 data，两次 `Platform.copyMemory`。

---

## 3. 优化方案设计

### 3.1 总体架构

```
                          ┌──────────────────────────┐
                          │    OdpsSplitScanner      │
                          │       getNext()          │
                          └──────────┬───────────────┘
                                     │
                    ┌────────────────┼────────────────┐
                    │                │                 │
            ┌───────┴──────┐ ┌──────┴───────┐ ┌──────┴───────┐
            │  ColumnBulk  │ │ ColumnBatch  │ │ColumnFallback│
            │  Copy Path   │ │ Convert Path │ │    Path      │
            │  (零拷贝)     │ │ (批量转换)    │ │ (逐值处理)    │
            └──────────────┘ └──────────────┘ └──────────────┘
                 ↑                  ↑                  ↑
     INT/BIGINT/FLOAT     BOOLEAN/DATE       ARRAY/MAP/STRUCT
     DOUBLE/TINYINT       DATETIME/CHAR       (复杂类型)
     SMALLINT/STRING      DECIMAL64
     BINARY/DECIMAL128
```

### 3.2 新增类：OdpsColumnBulkCopier

作为核心优化类, 封装所有直接拷贝和批量转换逻辑：

```java
public class OdpsColumnBulkCopier {

    // ============== 高效 Null 位图批量转换 ==============
    
    /**
     * 将 Arrow 的 bit-packed validity bitmap 转换为 OffHeap 的 byte[] null indicator。
     * 使用 256 项查找表, 每次处理 8 行。
     * 
     * @param arrowValidityAddr  Arrow validity buffer 的 native 地址
     * @param offHeapNullAddr    OffHeapColumnVector.nullsNativeAddress()
     * @param numRows            总行数
     */
    static void convertValidityBitmapToNulls(
            long arrowValidityAddr, long offHeapNullAddr, int numRows);
    
    // ============== 定长类型: 直接 memcpy ==============
    
    /**
     * 直接拷贝固定宽度类型的数据缓冲区。
     * 适用: TINYINT, SMALLINT, INT, BIGINT, FLOAT, DOUBLE, DECIMAL128
     */
    static void copyFixedWidthColumn(
            FieldVector arrowVector,
            OffHeapColumnVector offHeapVector,
            int numRows, int bytesPerValue);
    
    // ============== 变长类型: offset + data 双缓冲区拷贝 ==============
    
    /**
     * 直接拷贝变长类型 (STRING, VARCHAR, BINARY) 的 offset 和 data 缓冲区。
     */
    static void copyVariableWidthColumn(
            FieldVector arrowVector,
            OffHeapColumnVector offHeapVector,
            int numRows);
    
    // ============== 需要转换的类型: 批量处理 ==============
    
    static void batchConvertBoolean(FieldVector arrowVector, 
            OffHeapColumnVector offHeapVector, int numRows);
    
    static void batchConvertDate(FieldVector arrowVector, 
            OffHeapColumnVector offHeapVector, int numRows);
    
    static void batchConvertTimestamp(FieldVector arrowVector, 
            OffHeapColumnVector offHeapVector, int numRows, String timezone);
    
    static void batchConvertDecimal64(FieldVector arrowVector,
            OffHeapColumnVector offHeapVector, int numRows, int scale);
}
```

### 3.3 详细算法设计

#### 3.3.1 Null 位图高效批量转换

```
Arrow Validity Bitmap → 查找表 → OffHeap Null Byte Array

预计算 256 项 LUT, 每项是 8 个 byte:
  LUT[0b11111111] = [0,0,0,0,0,0,0,0]   // 全 valid → 全非 null
  LUT[0b00000000] = [1,1,1,1,1,1,1,1]   // 全 null → 全 null
  LUT[0b11011001] = [0,1,1,0,0,1,0,0]   // 部分 null

处理流程:
  fullBytes = numRows / 8
  for i in 0..fullBytes:
    byte b = read(arrowValidityAddr + i)
    write 8 bytes from LUT[b] to offHeapNullAddr + i*8
  
  // 处理尾部不足 8 行的部分
  remainingRows = numRows % 8
  if remainingRows > 0:
    byte b = read(arrowValidityAddr + fullBytes)
    write remainingRows bytes from LUT[b]
```

**性能增益**: 原始方式逐行处理 N 次，新方式 N/8 次查表 + memcpy。

另一个更高效的实现：直接用位操作，不用查找表：

```
快速路径检查:
  读取 Arrow validity 的一个 byte
  if byte == 0xFF:
    // 整个 8 行都非 null, 直接 memset 0 (其实 OffHeap 初始化时已经是 0)
    // 什么都不做 (reset 时已清零)
  else if byte == 0x00:
    // 整个 8 行都是 null, 批量写 1
    Platform.putLong(offHeapNullAddr + i*8, 0x0101010101010101L)
  else:
    // 混合情况, 用 LUT 或逐位处理
```

#### 3.3.2 定长数值类型直接拷贝

```java
// 以 INT 为例 (4 bytes/value)
static void copyFixedWidthColumn(FieldVector vector, 
        OffHeapColumnVector offHeap, int numRows, int bytesPerValue) {
    // 1. 拷贝数据
    long srcDataAddr = vector.getDataBuffer().memoryAddress();
    long dstDataAddr = offHeap.valuesNativeAddress();
    Platform.copyMemory(null, srcDataAddr, null, dstDataAddr, 
            (long) numRows * bytesPerValue);
    
    // 2. 转换 null 位图
    long srcValidityAddr = vector.getValidityBuffer().memoryAddress();
    long dstNullAddr = offHeap.nullsNativeAddress();
    convertValidityBitmapToNulls(srcValidityAddr, dstNullAddr, numRows);
    
    // 3. 更新 OffHeapColumnVector 状态
    offHeap.updateElementsAppended(numRows);
}
```

**API要求: OffHeapColumnVector 需要新增以下 public 方法:**

```java
// 在 OffHeapColumnVector 中新增:
public void updateElementsAppended(int count) {
    this.elementsAppended = count;
}

public void updateNumNulls(int count) {
    this.numNulls = count;
}
```

**性能增益对比 (4096 行 INT 列):**

| 步骤 | 当前实现 | 优化后 |
|------|---------|--------|
| 数据拷贝 | 4096 次 Platform.putInt | 1 次 Platform.copyMemory (16KB) |
| Null 处理 | 4096 次 isNullAt + 分支 | 512 次 LUT 查表 |
| 对象创建 | 4096 次 new OdpsColumnValue | 0 次 |
| 类型分发 | 4096 次 switch-case | 1 次 (仅入口判断) |
| 容量检查 | 4096 次 reserve() | 0 次 (预分配) |

#### 3.3.3 变长类型 (STRING/BINARY) 直接拷贝

```java
static void copyVariableWidthColumn(FieldVector vector, 
        OffHeapColumnVector offHeap, int numRows) {
    BaseVariableWidthVector varVector = (BaseVariableWidthVector) vector;
    
    // 1. 拷贝 offset buffer
    //    Arrow: int32[numRows+1], 从 offset[0]=0 开始
    //    OffHeap: 同样 int32[numRows+1], 从 offset[0]=0 开始
    long srcOffsetAddr = varVector.getOffsetBuffer().memoryAddress();
    long dstOffsetAddr = offHeap.arrayOffsetNativeAddress();
    long offsetBytes = (long)(numRows + 1) * 4;
    Platform.copyMemory(null, srcOffsetAddr, null, dstOffsetAddr, offsetBytes);
    
    // 2. 计算数据总长度
    int totalDataBytes = Platform.getInt(null, srcOffsetAddr + (long)numRows * 4);
    // (即 Arrow offset[numRows] - offset[0], 因为 offset[0]=0)
    
    // 3. 拷贝 data buffer
    long srcDataAddr = varVector.getDataBuffer().memoryAddress();
    long dstDataAddr = offHeap.arrayDataNativeAddress();
    // 注意: 需要确保子列的 capacity 足够
    offHeap.ensureChildCapacity(totalDataBytes);   // 新增方法
    Platform.copyMemory(null, srcDataAddr, null, dstDataAddr, totalDataBytes);
    
    // 4. 更新子列 elementsAppended
    offHeap.updateChildElementsAppended(totalDataBytes);  // 新增方法
    
    // 5. 转换 null 位图
    convertValidityBitmapToNulls(
        vector.getValidityBuffer().memoryAddress(),
        offHeap.nullsNativeAddress(), numRows);
    
    // 6. 更新状态
    offHeap.updateElementsAppended(numRows);
}
```

**注意事项:**
- Arrow 的 offset[0] 通常为 0，但如果是 sliced vector 则可能不为 0。需检查并做偏移校正。
- 子列向量的 capacity 可能不足以容纳全部数据，需要 ensure capacity。

#### 3.3.4 BOOLEAN 批量展开

```java
static void batchConvertBoolean(FieldVector vector, 
        OffHeapColumnVector offHeap, int numRows) {
    long srcDataAddr = vector.getDataBuffer().memoryAddress();
    long dstDataAddr = offHeap.valuesNativeAddress();
    
    // Arrow BitVector: 1 bit/值, bit=1 表示 true
    // OffHeap BOOLEAN: 1 byte/值, byte=1 表示 true
    int fullBytes = numRows / 8;
    for (int i = 0; i < fullBytes; i++) {
        byte packed = Platform.getByte(null, srcDataAddr + i);
        for (int bit = 0; bit < 8; bit++) {
            Platform.putByte(null, dstDataAddr + i * 8L + bit, 
                (byte)((packed >> bit) & 1));
        }
    }
    // 尾部处理
    int remaining = numRows % 8;
    if (remaining > 0) {
        byte packed = Platform.getByte(null, srcDataAddr + fullBytes);
        for (int bit = 0; bit < remaining; bit++) {
            Platform.putByte(null, dstDataAddr + (long)fullBytes * 8 + bit, 
                (byte)((packed >> bit) & 1));
        }
    }
    
    // null 位图转换
    convertValidityBitmapToNulls(
        vector.getValidityBuffer().memoryAddress(),
        offHeap.nullsNativeAddress(), numRows);
    offHeap.updateElementsAppended(numRows);
}
```

#### 3.3.5 DATE 批量转换

```
Arrow DateDayVector: int32 = epoch_days (距 1970-01-01 的天数)
OffHeap DATE:        int32 = Julian Date Number

转换公式 (避免创建 LocalDate 对象):
  julianDate = epochDays + 2440588
  // 2440588 = 1970-01-01 的 Julian Day Number
```

等等，这里需要验证。OffHeapColumnVector.convertToDate() 的计算方式：

```java
private int convertToDate(int year, int month, int day) {
    int century;
    int julianDate;
    if (month > 2) {
        month += 1; year += 4800;
    } else {
        month += 13; year += 4799;
    }
    century = year / 100;
    julianDate = year * 365 - 32167;
    julianDate += year / 4 - century + century / 4;
    julianDate += 7834 * month / 256 + day;
    return julianDate;
}
```

这是标准的 Julian Day Number 计算。1970-01-01 对应的 JDN = 2440588。

因此: **`julianDate = epochDays + 2440588`**

```java
static void batchConvertDate(FieldVector vector, 
        OffHeapColumnVector offHeap, int numRows) {
    long srcAddr = vector.getDataBuffer().memoryAddress();
    long dstAddr = offHeap.valuesNativeAddress();
    
    for (int i = 0; i < numRows; i++) {
        int epochDays = Platform.getInt(null, srcAddr + 4L * i);
        int julianDate = epochDays + 2440588;  // UNIX_EPOCH_JULIAN_DAY
        Platform.putInt(null, dstAddr + 4L * i, julianDate);
    }
    
    convertValidityBitmapToNulls(
        vector.getValidityBuffer().memoryAddress(),
        offHeap.nullsNativeAddress(), numRows);
    offHeap.updateElementsAppended(numRows);
}
```

**性能增益**: 避免了 `LocalDate.ofEpochDay()` 对象创建 + `getYear/getMonthValue/getDayOfMonth` 分解，
以及 OdpsColumnValue 包装和 appendValue switch。直接整数加法。

#### 3.3.6 DATETIME/TIMESTAMP 批量转换

需要将 Arrow 的 epoch 时间转换为 StarRocks 的编码格式: `julianDate << 40 | microsTimestamp`

```java
static void batchConvertTimestamp(FieldVector vector,
        OffHeapColumnVector offHeap, int numRows, 
        ArrowType.Timestamp timestampType) {
    long srcAddr = vector.getDataBuffer().memoryAddress();
    long dstAddr = offHeap.valuesNativeAddress();
    
    for (int i = 0; i < numRows; i++) {
        long epochTime = Platform.getLong(null, srcAddr + 8L * i);
        long micros = toMicros(epochTime, timestampType.getUnit());
        
        // 分解为日期和时间部分
        long epochSeconds = Math.floorDiv(micros, 1_000_000L);
        long microOfSecond = micros - epochSeconds * 1_000_000L;
        
        // epoch seconds → Julian date
        long epochDays = Math.floorDiv(epochSeconds, 86400L);
        long secondOfDay = epochSeconds - epochDays * 86400L;
        int julianDate = (int)(epochDays + 2440588L);
        
        // second of day → micros of day
        long microsOfDay = secondOfDay * 1_000_000L + microOfSecond;
        
        // 编码为 StarRocks timestamp 格式
        long encoded = ((long)julianDate << 40) | microsOfDay;
        Platform.putLong(null, dstAddr + 8L * i, encoded);
    }
    
    convertValidityBitmapToNulls(
        vector.getValidityBuffer().memoryAddress(),
        offHeap.nullsNativeAddress(), numRows);
    offHeap.updateElementsAppended(numRows);
}
```

**注意**: 当前实现通过 `Instant → LocalDateTime → getYear/getMonth/...` 转换，
涉及时区处理 (ZoneId.systemDefault) 和多个临时对象。
新实现全程用 long 算术运算，零对象分配。

但需注意时区问题：原始实现 `OdpsColumnValue.getDateTime()` 使用 `ZoneId.systemDefault()`，
如果 Arrow timestamp 带时区信息，批量转换可能需要相应处理。
如果 ODPS 返回的是 UTC timestamp（TIMESTAMP_NTZ），则无需时区转换。
需要根据 `ArrowType.Timestamp.getTimezone()` 判断。

#### 3.3.7 DECIMAL64 批量转换

Arrow 存储 Decimal128 (16 bytes LE)，StarRocks 需要 DECIMAL64 (8 bytes LE)。

```java
static void batchConvertDecimal64(FieldVector vector,
        OffHeapColumnVector offHeap, int numRows, int scale) {
    long srcAddr = vector.getDataBuffer().memoryAddress();
    long dstAddr = offHeap.valuesNativeAddress();
    
    for (int i = 0; i < numRows; i++) {
        // Arrow Decimal128: 16 bytes LE, 低8字节就是 int64 值 (如果精度<=18, 值在 int64 范围内)
        long value = Platform.getLong(null, srcAddr + 16L * i);
        Platform.putLong(null, dstAddr + 8L * i, value);
    }
    
    convertValidityBitmapToNulls(
        vector.getValidityBuffer().memoryAddress(),
        offHeap.nullsNativeAddress(), numRows);
    offHeap.updateElementsAppended(numRows);
}
```

**正确性论证**: DECIMAL64 精度 ≤ 18，unscaled value 在 int64 范围内。
Arrow Decimal128 以 little-endian 存储，低 8 字节 = int64 低位。
对于精度 ≤ 18 的 decimal，高 8 字节要么全 0 (正数) 要么全 0xFF (负数，符号扩展)。
因此直接取低 8 字节等价于原始值的 int64 表示。

### 3.4 OffHeapColumnVector 需新增的 API

```java
// === 直接状态设置 (支持 bulk copy) ===

/** 设置已追加元素数量 (用于 bulk copy 后更新状态) */
public void setElementsAppended(int count) {
    this.elementsAppended = count;
}

/** 设置 null 计数 */
public void setNumNulls(int count) {
    this.numNulls = count;
}

/** 确保子列容量足够 (用于 STRING/BINARY bulk copy) */
public void ensureChildCapacity(int requiredBytes) {
    childColumns[0].reserve(requiredBytes);
}

/** 设置子列的 elementsAppended (用于 STRING/BINARY bulk copy) */
public void setChildElementsAppended(int count) {
    childColumns[0].elementsAppended = count;
}
```

注意: `reserve()` 方法目前是 private，需要改为 package-private 或增加封装方法。

### 3.5 OffHeapTable 内存复用优化

当前每次 `getNextOffHeapChunk()` 调用都会调用 `initOffHeapTable()` 重新分配内存，
而 `finishOffHeapTable()` 后 BE 消费完数据会释放。这导致频繁的内存分配/释放。

**优化方案：复用 OffHeapTable**

```java
// ConnectorScanner 中修改
private OffHeapTable reusableTable;

private void initOffHeapTable() {
    if (reusableTable == null) {
        reusableTable = new OffHeapTable(types, fields, tableSize);
    } else {
        reusableTable.reset();  // 重置状态, 保留内存
    }
    offHeapTable = reusableTable;
}
```

```java
// OffHeapTable 新增 reset 方法
public void reset() {
    for (OffHeapColumnVector v : vectors) {
        v.reset();  // 已有方法, 重置 elementsAppended 和 numNulls
    }
    meta.reset();
    numRows = 0;
}
```

**注意事项**: 
- 此优化需要确认 BE 侧消费完 offheap 数据后不会释放 java 侧的内存。
- 如果 BE 通过 `releaseOffHeapTable()` 释放内存，则复用方案需要调整生命周期。
- 当前 `ConnectorScanner.getNextOffHeapChunk()` 没有在返回后释放 table，
  而是在下一次 `initOffHeapTable()` 中创建新的（旧的由 GC 回收），因此复用是可行的。
- 但是 `OffHeapColumnVector.close()` 会调用 `Platform.freeMemory`，所以 GC 并不会回收 off-heap 内存。
  需要确认 BE 侧是否有调用 release。如果 BE 不释放，则当前存在内存泄漏。

**更安全的替代方案**: 不改变生命周期，但在 `initOffHeapTable()` 中先释放旧的再创建新的。
这虽然没有实现复用，但至少避免了 GC 导致的不确定性问题。

---

## 4. 改造后的 getNext() 实现

```java
@Override
public int getNext() throws IOException {
    try (ThreadContextClassLoader ignored = new ThreadContextClassLoader(classLoader)) {
        if (!reader.hasNext()) {
            return 0;
        }
        
        VectorSchemaRoot batch = reader.get();
        int rowCount = batch.getRowCount();
        List<FieldVector> fieldVectors = batch.getFieldVectors();
        List<Field> fields = batch.getSchema().getFields();
        
        for (int i = 0; i < fieldVectors.size(); i++) {
            FieldVector arrowVector = fieldVectors.get(i);
            String fieldName = fields.get(i).getName();
            int fieldIndex = nameIndexMap.get(fieldName);
            OffHeapColumnVector offHeapVector = offHeapTable.vectors[fieldIndex];
            Column column = requireColumns[fieldIndex];
            
            copyColumn(arrowVector, offHeapVector, column, rowCount);
        }
        
        return rowCount;
    } catch (Exception e) {
        close();
        throw new IOException("Failed to get next chunk: " + e.getMessage(), e);
    }
}

private void copyColumn(FieldVector arrowVector, OffHeapColumnVector offHeapVector,
                         Column column, int numRows) {
    switch (column.getTypeInfo().getOdpsType()) {
        case TINYINT:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 1);
            break;
        case SMALLINT:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 2);
            break;
        case INT:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 4);
            break;
        case BIGINT:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 8);
            break;
        case FLOAT:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 4);
            break;
        case DOUBLE:
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 8);
            break;
        case BOOLEAN:
            OdpsColumnBulkCopier.batchConvertBoolean(arrowVector, offHeapVector, numRows);
            break;
        case DATE:
            OdpsColumnBulkCopier.batchConvertDate(arrowVector, offHeapVector, numRows);
            break;
        case DATETIME:
        case TIMESTAMP:
            OdpsColumnBulkCopier.batchConvertTimestamp(arrowVector, offHeapVector, numRows,
                (ArrowType.Timestamp)((TimeStampVector) arrowVector).getField().getType());
            break;
        case DECIMAL:
            copyDecimalColumn(arrowVector, offHeapVector, column, numRows);
            break;
        case STRING:
        case VARCHAR:
        case BINARY:
            OdpsColumnBulkCopier.copyVariableWidthColumn(arrowVector, offHeapVector, numRows);
            break;
        case CHAR:
            // CHAR 需要 trim, 回退到逐值处理
            fallbackCopyColumn(arrowVector, offHeapVector, column, numRows);
            break;
        case JSON:
            OdpsColumnBulkCopier.copyVariableWidthColumn(arrowVector, offHeapVector, numRows);
            break;
        case ARRAY:
        case MAP:
        case STRUCT:
            // 复杂类型回退到逐值处理
            fallbackCopyColumn(arrowVector, offHeapVector, column, numRows);
            break;
    }
}

private void copyDecimalColumn(FieldVector arrowVector, OffHeapColumnVector offHeapVector,
                                Column column, int numRows) {
    ColumnType ct = OdpsTypeUtils.convertToColumnType(column);
    if (ct.getTypeValue() == ColumnType.TypeValue.DECIMAL128) {
        // Arrow Decimal128 → OffHeap DECIMAL128: 直接 copy (都是 16 bytes LE)
        OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, offHeapVector, numRows, 16);
    } else if (ct.getTypeValue() == ColumnType.TypeValue.DECIMAL64) {
        // Arrow Decimal128 → OffHeap DECIMAL64: 取低 8 bytes
        OdpsColumnBulkCopier.batchConvertDecimal64(arrowVector, offHeapVector, numRows);
    } else {
        // DECIMAL32 或 STRING 回退
        fallbackCopyColumn(arrowVector, offHeapVector, column, numRows);
    }
}

/** 回退路径: 保持与当前实现相同的逐值处理逻辑 */
private void fallbackCopyColumn(FieldVector arrowVector, OffHeapColumnVector offHeapVector,
                                 Column column, int numRows) {
    ArrowVectorAccessor accessor = OdpsTypeUtils.createColumnVectorAccessor(
            arrowVector, column.getTypeInfo());
    for (int row = 0; row < numRows; row++) {
        Object data = OdpsTypeUtils.getData(accessor, column.getTypeInfo(), row);
        if (data == null) {
            offHeapVector.appendValue(null);
        } else {
            offHeapVector.appendValue(
                new OdpsColumnValue(data, column.getTypeInfo(), timezone));
        }
    }
}
```

### 4.1 需要获取 OffHeapTable 内部 vectors 的访问权限

当前 `ConnectorScanner` 通过 `appendData(index, value)` 间接访问 `offHeapTable.vectors[index]`。
新方案需要直接访问 vector 以进行 bulk copy。

方案 A: 在 OffHeapTable 上增加 getter:
```java
// OffHeapTable 新增
public OffHeapColumnVector getVector(int index) {
    return vectors[index];
}
```

方案 B: `vectors` 字段已经是 `public`（当前就是如此），可直接访问。实际上当前 `OffHeapTable.vectors` 就是 public 字段。

但 `ConnectorScanner` 中 `offHeapTable` 是 private 的。需要增加 getter 或 protected 访问。

```java
// ConnectorScanner 新增
protected OffHeapTable getOffHeapTableInternal() {
    return offHeapTable;
}
```

实际上当前已有 `public OffHeapTable getOffHeapTable()`。✅ 无需修改。

---

## 5. 优化收益预估

### 5.1 定量分析 (假设 batch=4096 行, 10 列)

| 指标 | 当前实现 | 优化后 | 改善倍数 |
|------|---------|--------|---------|
| Java 对象创建/batch | 40960 (OdpsColumnValue) | ~0 (仅 fallback 路径) | ∞ |
| Platform.put* 调用/batch | 40960 | ~10 (每列 1次 copyMemory) | ~4000x |
| switch-case 分发/batch | 40960 | ~10 (每列入口 1次) | ~4000x |
| reserve() 容量检查/batch | 40960 | 0 (预分配) | ∞ |
| Arrow accessor 调用/batch | 40960 | 0 (直接读buffer) | ∞ |

### 5.2 按类型的收益

| 类型 | 优化路径 | 估计提升 |
|------|---------|---------|
| INT/BIGINT/FLOAT/DOUBLE | 单次 memcpy | **10-50x** |
| STRING/VARCHAR/BINARY | 双次 memcpy (offset+data) | **5-20x** |
| DECIMAL128 | 单次 memcpy | **10-30x** |
| DECIMAL64 | 批量取低8字节 | **5-10x** |
| DATE | 批量整数加法 | **5-15x** |
| DATETIME | 批量算术转换 | **3-10x** |
| BOOLEAN | 批量位展开 | **3-8x** |
| CHAR | 回退 (需trim) | 1x (不变) |
| ARRAY/MAP/STRUCT | 回退 | 1x (不变) |

### 5.3 适用场景

此优化对以下场景效果最显著：
- **宽表扫描** (多列, 尤其是数值和字符串列)
- **大批量读取** (fetchSize 较大)
- **简单类型为主** (INT, BIGINT, STRING 等在 OLAP 场景最常见)

---

## 6. 实现注意事项

### 6.1 Arrow Vector Slice 问题

Arrow vector 可能是另一个 vector 的 slice（例如通过 `getObject(offset, length)` 创建），
此时 `getDataBuffer().memoryAddress()` 返回的是底层完整 buffer 的地址，
而 vector 的起始位置可能不是 buffer 的起始位置。

**解决方案**: 检查 `vector.getOffsetBuffer()` 或使用 `vector.getDataBuffer().memoryAddress() + offset`。
不过从 ODPS `SplitReader` 返回的 `VectorSchemaRoot` 通常是独立创建的，不是 slice，
但为了安全，应使用 `vector.getValueCount()` 和 `vector.getDataBuffer().readerIndex()` 进行校验。

### 6.2 内存对齐

OffHeapColumnVector 通过 `Platform.allocateMemory` 分配内存，返回的地址通常是 8 字节对齐的。
Arrow 的 buffer 默认 64 字节对齐。因此 `Platform.copyMemory` 可以高效执行。

### 6.3 CHAR 类型的 trim 处理

当前 `OdpsTypeUtils.getData()` 中对 CHAR 类型做 `replaceAll("\\s+$", "")` (正则 trim)。
这本身也是性能问题, 可以优化为手动从尾部查找非空格字符, 避免正则开销。
但由于 CHAR 相对少见, 可以作为后续优化。

### 6.4 Timestamp 时区处理

当前实现: `OdpsColumnValue.getDateTime()` → `LocalDateTime.ofInstant(ts, ZoneId.systemDefault())`

批量转换需要确认 ODPS 返回的 timestamp 是否带时区:
- `DATETIME` 类型: ODPS 文档说是 UTC+8, 但 Arrow 返回的可能是 NTZ
- `TIMESTAMP_NTZ`: 无时区
- `TIMESTAMP`: 有时区

需要根据具体行为测试确认。如果需要时区转换, 可以预计算 UTC offset (秒级), 
在批量循环中加减即可，不需要创建 ZoneId 对象。

### 6.5 OffHeapColumnVector 的封装性

直接修改 `elementsAppended` 和 `numNulls` 字段破坏了封装性。
**替代方案**: 在 OffHeapColumnVector 中增加专门的 bulk load 方法，
将 Arrow buffer 信息作为参数, 内部完成所有状态更新:

```java
/**
 * 从 Arrow 固定宽度向量批量加载数据。
 * @param dataAddr     Arrow data buffer 的 native 地址
 * @param validityAddr Arrow validity buffer 的 native 地址
 * @param numRows      行数
 * @param bytesPerValue 每个值的字节数
 */
public void bulkLoadFromArrowFixedWidth(long dataAddr, long validityAddr, 
                                         int numRows, int bytesPerValue) {
    reserve(numRows);
    Platform.copyMemory(null, dataAddr, null, data, (long) numRows * bytesPerValue);
    convertValidityBitmapToNulls(validityAddr, nulls, numRows);
    elementsAppended = numRows;
    numNulls = countNulls(numRows);
}
```

这样保持了封装性，同时支持高效的批量加载。

---

## 7. 总结

### 7.1 优化措施优先级

| 优先级 | 优化措施 | 影响范围 | 难度 |
|--------|---------|---------|------|
| **P0** | 定长类型直接 memcpy | INT/BIGINT/FLOAT/DOUBLE/TINYINT/SMALLINT | 低 |
| **P0** | Null 位图批量转换 | 所有类型 | 低 |
| **P1** | STRING/BINARY buffer 直接拷贝 | STRING/VARCHAR/BINARY | 中 |
| **P1** | DATE 批量整数转换 | DATE | 低 |
| **P1** | DATETIME 批量算术转换 | DATETIME/TIMESTAMP | 中 |
| **P2** | DECIMAL128 直接拷贝 | DECIMAL (高精度) | 低 |
| **P2** | DECIMAL64 批量取低 8 字节 | DECIMAL (低精度) | 低 |
| **P2** | BOOLEAN 批量位展开 | BOOLEAN | 低 |
| **P3** | OffHeapTable 内存复用 | 所有类型 | 中 |
| **P3** | CHAR trim 优化 (去除正则) | CHAR | 低 |

### 7.2 需要修改的文件

| 文件 | 修改内容 |
|------|---------|
| `OffHeapColumnVector.java` | 新增 bulk load API, 暴露 setter |
| `OdpsSplitScanner.java` | 重写 getNext(), 按类型分发到不同 copy 路径 |
| `OdpsColumnBulkCopier.java` (新增) | 核心批量拷贝/转换逻辑 |
| `ConnectorScanner.java` | (可选) 内存复用支持 |
| `OffHeapTable.java` | (可选) 新增 reset() 方法 |

### 7.3 风险

1. **Arrow vector slice**: 需要处理非零起始 offset 的情况
2. **Timestamp 时区**: 批量转换可能与逐值转换在时区处理上不一致
3. **Decimal 精度**: DECIMAL64 取低 8 字节前需确认值在 int64 范围内 (通过精度 ≤ 18 保证)
4. **线程安全**: OffHeapColumnVector 的新 setter 方法可能导致并发问题 (但当前已是单线程使用)
5. **BE 侧内存管理**: OffHeapTable 复用需要确认 BE 的内存消费模式
