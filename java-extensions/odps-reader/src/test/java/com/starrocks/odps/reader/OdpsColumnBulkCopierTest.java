// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.odps.reader;

import com.aliyun.odps.data.Binary;
import com.aliyun.odps.table.arrow.accessor.ArrowDecimalAccessor;
import com.aliyun.odps.table.arrow.accessor.ArrowTimestampAccessor;
import com.aliyun.odps.table.arrow.accessor.ArrowVarBinaryAccessor;
import com.aliyun.odps.table.arrow.accessor.ArrowVectorAccessor;
import com.aliyun.odps.type.TypeInfo;
import com.aliyun.odps.type.TypeInfoFactory;
import com.starrocks.jni.connector.ColumnType;
import com.starrocks.jni.connector.OffHeapColumnVector;
import com.starrocks.utils.Platform;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeStampMicroVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests OdpsColumnBulkCopier by comparing bulk-copy results against the original per-value path.
 * For each supported type, Arrow vectors are filled with test data (including nulls),
 * then both the old path (OdpsTypeUtils.getData + OdpsColumnValue + appendValue) and the
 * new path (OdpsColumnBulkCopier) produce OffHeap column vectors, which are compared byte-by-byte.
 */
public class OdpsColumnBulkCopierTest {

    private static final int NUM_ROWS = 8;
    private static BufferAllocator allocator;

    @BeforeAll
    static void setUp() {
        System.setProperty("starrocks.fe.test", "true");
        allocator = new RootAllocator();
    }

    @AfterAll
    static void tearDown() {
        allocator.close();
    }

    // ========== TINYINT ==========
    @Test
    void testTinyInt() {
        byte[] values = {1, 0, -128, 127, 0, 42, 0, -1};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.TINYINT;

        try (TinyIntVector vector = new TinyIntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.TINYINT);
        }
    }

    // ========== SMALLINT ==========
    @Test
    void testSmallInt() {
        short[] values = {100, 0, -32768, 32767, 0, 1000, 0, -1};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.SMALLINT;

        try (SmallIntVector vector = new SmallIntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.SHORT);
        }
    }

    // ========== INT ==========
    @Test
    void testInt() {
        int[] values = {42, 0, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, 12345, 0, -1};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.INT;

        try (IntVector vector = new IntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.INT);
        }
    }

    // ========== BIGINT ==========
    @Test
    void testBigInt() {
        long[] values = {1234567890123L, 0, Long.MIN_VALUE, Long.MAX_VALUE, 0, -1, 0, 42};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.BIGINT;

        try (BigIntVector vector = new BigIntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.LONG);
        }
    }

    // ========== FLOAT ==========
    @Test
    void testFloat() {
        float[] values = {3.14f, 0, Float.MIN_VALUE, Float.MAX_VALUE, 0.0f, -1.5f, 0, Float.NaN};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.FLOAT;

        try (Float4Vector vector = new Float4Vector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.FLOAT);
        }
    }

    // ========== DOUBLE ==========
    @Test
    void testDouble() {
        double[] values = {2.71828, 0, Double.MIN_VALUE, Double.MAX_VALUE, 0.0, -1.5, 0, Double.NaN};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.DOUBLE;

        try (Float8Vector vector = new Float8Vector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);
            compareFixedWidth(vector, typeInfo, ColumnType.TypeValue.DOUBLE);
        }
    }

    // ========== BOOLEAN ==========
    @Test
    void testBoolean() {
        boolean[] values = {true, false, false, true, false, true, false, false};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.BOOLEAN;

        try (BitVector vector = new BitVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i] ? 1 : 0);
                }
            }
            vector.setValueCount(NUM_ROWS);

            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.BOOLEAN));
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.BOOLEAN));
            try {
                // Old path
                fillOldPath(oldVec, vector, typeInfo);
                // New path
                OdpsColumnBulkCopier.batchConvertBoolean(vector, newVec, NUM_ROWS);
                int numNulls = OdpsColumnBulkCopier.convertNulls(
                        vector.getValidityBuffer().memoryAddress(), newVec.nullsNativeAddress(), NUM_ROWS);
                newVec.setNumNulls(numNulls);
                newVec.setElementsAppended(NUM_ROWS);

                compareVectors(oldVec, newVec, 1, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== STRING ==========
    @Test
    void testString() {
        String[] values = {"hello", null, "", "你好世界", "test", "a longer string value", null, "end"};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.STRING;

        try (VarCharVector vector = new VarCharVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i].getBytes(StandardCharsets.UTF_8));
                }
            }
            vector.setValueCount(NUM_ROWS);

            ColumnType ct = new ColumnType("col", ColumnType.TypeValue.STRING);
            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            ColumnType ct2 = new ColumnType("col", ColumnType.TypeValue.STRING);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPath(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.copyVariableWidthColumn(vector, newVec, NUM_ROWS);

                compareStringVectors(oldVec, newVec, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== BINARY ==========
    @Test
    void testBinary() {
        byte[][] values = {
                {1, 2, 3}, null, {}, {(byte) 0xFF}, {4, 5}, {6, 7, 8, 9}, null, {10}
        };
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.BINARY;

        try (VarBinaryVector vector = new VarBinaryVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);

            ColumnType ct = new ColumnType("col", ColumnType.TypeValue.BINARY);
            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            ColumnType ct2 = new ColumnType("col", ColumnType.TypeValue.BINARY);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPathBinary(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.copyVariableWidthColumn(vector, newVec, NUM_ROWS);

                compareStringVectors(oldVec, newVec, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== DATE ==========
    @Test
    void testDate() {
        int[] epochDays = {18000, 0, 0, -1, 18500, 19000, 0, 365};
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.DATE;

        try (DateDayVector vector = new DateDayVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, epochDays[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);

            ColumnType ct = new ColumnType("col", ColumnType.TypeValue.DATE);
            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            ColumnType ct2 = new ColumnType("col", ColumnType.TypeValue.DATE);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPath(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.batchConvertDate(vector, newVec, NUM_ROWS);
                int numNulls = OdpsColumnBulkCopier.convertNulls(
                        vector.getValidityBuffer().memoryAddress(), newVec.nullsNativeAddress(), NUM_ROWS);
                newVec.setNumNulls(numNulls);
                newVec.setElementsAppended(NUM_ROWS);

                compareVectors(oldVec, newVec, 4, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== DATETIME (TIMESTAMP MICROS) ==========
    @Test
    void testDatetime() {
        // epoch microseconds
        long[] epochMicros = {
                1686825045123456L,  // 2023-06-15 10:30:45.123456 UTC
                0,
                0L,                 // epoch
                -1_000_000L,        // 1969-12-31 23:59:59.000000 UTC
                1234567890_000_000L,
                86400_000_000L,     // one day after epoch
                0,
                1000_000_000_000L
        };
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        TypeInfo typeInfo = TypeInfoFactory.DATETIME;

        try (TimeStampMicroVector vector = new TimeStampMicroVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, epochMicros[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);

            ColumnType ct = new ColumnType("col", ColumnType.TypeValue.DATETIME);
            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            ColumnType ct2 = new ColumnType("col", ColumnType.TypeValue.DATETIME);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPathTimestamp(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.batchConvertTimestamp(vector, newVec, NUM_ROWS);

                compareVectors(oldVec, newVec, 8, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== DECIMAL128 ==========
    @Test
    void testDecimal128() {
        BigDecimal[] values = {
                new BigDecimal("123456789012345678901234567890.12345"),
                null,
                BigDecimal.ZERO.setScale(5),
                new BigDecimal("-999999999999999999999999999.99999"),
                new BigDecimal("1.00001"),
                new BigDecimal("99999999999999999.99999"),
                null,
                new BigDecimal("-1.00000")
        };
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        int precision = 35;
        int scale = 5;

        try (DecimalVector vector = new DecimalVector("col", allocator, precision, scale)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);

            // DECIMAL128 type
            String typeName = String.format("decimal(%d,%d)", precision, scale);
            ColumnType ct = new ColumnType("col", typeName);
            ct.setScale(scale);
            ColumnType ct2 = new ColumnType("col", typeName);
            ct2.setScale(scale);

            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPathDecimal(oldVec, vector, isNull);
                OdpsColumnBulkCopier.copyDecimal128Column(vector, newVec, NUM_ROWS);

                compareVectors(oldVec, newVec, 16, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== DECIMAL64 ==========
    @Test
    void testDecimal64() {
        BigDecimal[] values = {
                new BigDecimal("1234567890.12"),
                null,
                BigDecimal.ZERO.setScale(2),
                new BigDecimal("-9999999999999999.99"),
                new BigDecimal("0.01"),
                new BigDecimal("1000000.50"),
                null,
                new BigDecimal("-1.00")
        };
        boolean[] isNull = {false, true, false, false, false, false, true, false};
        int precision = 18;
        int scale = 2;

        // Arrow still uses Decimal128 format (16 bytes per value)
        try (DecimalVector vector = new DecimalVector("col", allocator, precision, scale)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                if (isNull[i]) {
                    vector.setNull(i);
                } else {
                    vector.set(i, values[i]);
                }
            }
            vector.setValueCount(NUM_ROWS);

            // DECIMAL64 type (precision <= 18)
            String typeName = String.format("decimal(%d,%d)", precision, scale);
            ColumnType ct = new ColumnType("col", typeName);
            ct.setScale(scale);
            ColumnType ct2 = new ColumnType("col", typeName);
            ct2.setScale(scale);

            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS, ct);
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS, ct2);
            try {
                fillOldPathDecimal(oldVec, vector, isNull);
                OdpsColumnBulkCopier.convertDecimal64Column(vector, newVec, NUM_ROWS);

                compareVectors(oldVec, newVec, 8, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== Test with all-null column ==========
    @Test
    void testAllNulls() {
        TypeInfo typeInfo = TypeInfoFactory.INT;
        try (IntVector vector = new IntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                vector.setNull(i);
            }
            vector.setValueCount(NUM_ROWS);

            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.INT));
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.INT));
            try {
                fillOldPath(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.copyFixedWidthColumn(vector, newVec, NUM_ROWS);
                // All rows should be null
                for (int i = 0; i < NUM_ROWS; i++) {
                    assertEquals(oldVec.isNullAt(i), newVec.isNullAt(i),
                            "Null mismatch at row " + i);
                    assertEquals(true, newVec.isNullAt(i));
                }
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== Test with no-null column ==========
    @Test
    void testNoNulls() {
        TypeInfo typeInfo = TypeInfoFactory.INT;
        try (IntVector vector = new IntVector("col", allocator)) {
            vector.allocateNew(NUM_ROWS);
            for (int i = 0; i < NUM_ROWS; i++) {
                vector.set(i, i * 100);
            }
            vector.setValueCount(NUM_ROWS);

            OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.INT));
            OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS,
                    new ColumnType("col", ColumnType.TypeValue.INT));
            try {
                fillOldPath(oldVec, vector, typeInfo);
                OdpsColumnBulkCopier.copyFixedWidthColumn(vector, newVec, NUM_ROWS);
                compareVectors(oldVec, newVec, 4, NUM_ROWS);
            } finally {
                oldVec.close();
                newVec.close();
            }
        }
    }

    // ========== Helper: fill using old per-value path ==========

    private void fillOldPath(OffHeapColumnVector vec, FieldVector arrowVector,
                              TypeInfo typeInfo) {
        ArrowVectorAccessor accessor = OdpsTypeUtils.createColumnVectorAccessor(arrowVector, typeInfo);
        for (int i = 0; i < NUM_ROWS; i++) {
            Object data = OdpsTypeUtils.getData(accessor, typeInfo, i);
            if (data == null) {
                vec.appendNull();
            } else {
                vec.appendValue(new OdpsColumnValue(data, typeInfo, null));
            }
        }
    }

    private void fillOldPathBinary(OffHeapColumnVector vec, VarBinaryVector arrowVector,
                                    TypeInfo typeInfo) {
        ArrowVarBinaryAccessor accessor = new ArrowVarBinaryAccessor(arrowVector);
        for (int i = 0; i < NUM_ROWS; i++) {
            if (accessor.isNullAt(i)) {
                vec.appendNull();
            } else {
                Binary binary = new Binary(accessor.getBinary(i));
                vec.appendValue(new OdpsColumnValue(binary, typeInfo, null));
            }
        }
    }

    private void fillOldPathTimestamp(OffHeapColumnVector vec, TimeStampMicroVector arrowVector,
                                      TypeInfo typeInfo) {
        ArrowTimestampAccessor accessor = new ArrowTimestampAccessor(arrowVector);
        for (int i = 0; i < NUM_ROWS; i++) {
            if (accessor.isNullAt(i)) {
                vec.appendNull();
            } else {
                long epochMicros = accessor.getEpochTime(i);
                long secs = Math.floorDiv(epochMicros, 1_000_000L);
                long mos = epochMicros - secs * 1_000_000L;
                Instant instant = Instant.ofEpochSecond(secs, mos * 1000);
                LocalDateTime ldt = LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
                vec.appendDateTime(ldt);
            }
        }
    }

    private void fillOldPathDecimal(OffHeapColumnVector vec, DecimalVector arrowVector,
                                     boolean[] isNull) {
        ArrowDecimalAccessor accessor = new ArrowDecimalAccessor(arrowVector);
        for (int i = 0; i < NUM_ROWS; i++) {
            if (isNull[i]) {
                vec.appendNull();
            } else {
                BigDecimal value = accessor.getDecimal(i);
                vec.appendDecimal(value);
            }
        }
    }

    // ========== Comparison helpers ==========

    /**
     * Compare two OffHeapColumnVectors for fixed-width types.
     * Compares the nulls buffer byte-by-byte and data buffer for non-null rows.
     */
    private void compareVectors(OffHeapColumnVector oldVec, OffHeapColumnVector newVec,
                                 int bytesPerValue, int numRows) {
        // Compare null indicators
        for (int i = 0; i < numRows; i++) {
            byte oldNull = Platform.getByte(null, oldVec.nullsNativeAddress() + i);
            byte newNull = Platform.getByte(null, newVec.nullsNativeAddress() + i);
            assertEquals(oldNull, newNull, "Null indicator mismatch at row " + i);
        }

        // Compare data for non-null rows
        for (int i = 0; i < numRows; i++) {
            if (!oldVec.isNullAt(i)) {
                for (int b = 0; b < bytesPerValue; b++) {
                    long offset = (long) i * bytesPerValue + b;
                    byte oldByte = Platform.getByte(null, oldVec.valuesNativeAddress() + offset);
                    byte newByte = Platform.getByte(null, newVec.valuesNativeAddress() + offset);
                    assertEquals(oldByte, newByte,
                            String.format("Data mismatch at row %d, byte %d", i, b));
                }
            }
        }
    }

    /**
     * Compare two OffHeapColumnVectors for variable-width types (STRING/BINARY).
     * Compares nulls, offsets, and data bytes.
     */
    private void compareStringVectors(OffHeapColumnVector oldVec, OffHeapColumnVector newVec,
                                       int numRows) {
        // Compare null indicators
        for (int i = 0; i < numRows; i++) {
            byte oldNull = Platform.getByte(null, oldVec.nullsNativeAddress() + i);
            byte newNull = Platform.getByte(null, newVec.nullsNativeAddress() + i);
            assertEquals(oldNull, newNull, "Null indicator mismatch at row " + i);
        }

        // Compare offsets (numRows + 1 int32 values)
        for (int i = 0; i <= numRows; i++) {
            int oldOffset = Platform.getInt(null, oldVec.arrayOffsetNativeAddress() + 4L * i);
            int newOffset = Platform.getInt(null, newVec.arrayOffsetNativeAddress() + 4L * i);
            assertEquals(oldOffset, newOffset, "Offset mismatch at index " + i);
        }

        // Compare data bytes
        int totalDataBytes = Platform.getInt(null, oldVec.arrayOffsetNativeAddress() + 4L * numRows);
        for (int b = 0; b < totalDataBytes; b++) {
            byte oldByte = Platform.getByte(null, oldVec.arrayDataNativeAddress() + b);
            byte newByte = Platform.getByte(null, newVec.arrayDataNativeAddress() + b);
            assertEquals(oldByte, newByte, "Data byte mismatch at position " + b);
        }
    }

    /**
     * Helper: compare fixed-width result using the bulk copier method directly
     * against the old per-value path.
     */
    private void compareFixedWidth(FieldVector arrowVector, TypeInfo typeInfo,
                                    ColumnType.TypeValue colTypeValue) {
        int bytesPerValue = colTypeValue == ColumnType.TypeValue.TINYINT ? 1
                : colTypeValue == ColumnType.TypeValue.SHORT ? 2
                : colTypeValue == ColumnType.TypeValue.INT ? 4
                : colTypeValue == ColumnType.TypeValue.LONG ? 8
                : colTypeValue == ColumnType.TypeValue.FLOAT ? 4
                : colTypeValue == ColumnType.TypeValue.DOUBLE ? 8
                : -1;

        OffHeapColumnVector oldVec = new OffHeapColumnVector(NUM_ROWS,
                new ColumnType("col", colTypeValue));
        OffHeapColumnVector newVec = new OffHeapColumnVector(NUM_ROWS,
                new ColumnType("col", colTypeValue));
        try {
            fillOldPath(oldVec, arrowVector, typeInfo);
            OdpsColumnBulkCopier.copyFixedWidthColumn(arrowVector, newVec, NUM_ROWS);
            compareVectors(oldVec, newVec, bytesPerValue, NUM_ROWS);
        } finally {
            oldVec.close();
            newVec.close();
        }
    }
}
