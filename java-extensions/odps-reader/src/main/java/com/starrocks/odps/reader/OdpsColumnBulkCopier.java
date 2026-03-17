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

import com.starrocks.jni.connector.OffHeapColumnVector;
import com.starrocks.utils.Platform;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.vector.BaseVariableWidthVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.types.pojo.ArrowType;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;

/**
 * Bulk copies data from Arrow FieldVectors to OffHeapColumnVectors,
 * bypassing per-row object allocation for better performance.
 */
public class OdpsColumnBulkCopier {

    // Julian Day Number at Unix epoch (1970-01-01)
    private static final int UNIX_EPOCH_JULIAN_DAY = 2440588;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long MICROS_PER_DAY = 86400L * MICROS_PER_SECOND;
    private static final int TIMESTAMP_BITS = 40;

    /**
     * Convert Arrow validity bitmap to OffHeap null indicator.
     * Arrow: bit-packed, 1 = valid, 0 = null.
     * OffHeap: byte per row, 1 = null, 0 = valid.
     *
     * @return number of nulls
     */
    static int convertNulls(long arrowValidityAddr, long offHeapNullAddr, int numRows) {
        int numNulls = 0;
        int fullBytes = numRows / 8;
        for (int i = 0; i < fullBytes; i++) {
            byte validityByte = Platform.getByte(null, arrowValidityAddr + i);
            if (validityByte == (byte) 0xFF) {
                // All 8 values valid - write 8 zero bytes
                Platform.putLong(null, offHeapNullAddr + (long) i * 8, 0L);
            } else if (validityByte == 0) {
                // All 8 values null
                Platform.putLong(null, offHeapNullAddr + (long) i * 8, 0x0101010101010101L);
                numNulls += 8;
            } else {
                // Mixed - process bit by bit
                for (int bit = 0; bit < 8; bit++) {
                    boolean valid = ((validityByte >> bit) & 1) == 1;
                    Platform.putByte(null, offHeapNullAddr + (long) i * 8 + bit,
                            valid ? (byte) 0 : (byte) 1);
                    if (!valid) {
                        numNulls++;
                    }
                }
            }
        }
        // Handle remaining rows
        int remaining = numRows % 8;
        if (remaining > 0) {
            byte validityByte = Platform.getByte(null, arrowValidityAddr + fullBytes);
            for (int bit = 0; bit < remaining; bit++) {
                boolean valid = ((validityByte >> bit) & 1) == 1;
                Platform.putByte(null, offHeapNullAddr + (long) fullBytes * 8 + bit,
                        valid ? (byte) 0 : (byte) 1);
                if (!valid) {
                    numNulls++;
                }
            }
        }
        return numNulls;
    }

    /**
     * Copy a fixed-width column where Arrow and OffHeap use identical memory layout.
     * Supports: TINYINT(1B), SMALLINT(2B), INT(4B), BIGINT(8B), FLOAT(4B), DOUBLE(8B).
     */
    static void copyFixedWidthColumn(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        int bytesPerValue = getBytesPerValue(arrowVector);
        long srcDataAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstDataAddr = offHeapVector.valuesNativeAddress();
        Platform.copyMemory(null, srcDataAddr, null, dstDataAddr, (long) numRows * bytesPerValue);
        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Copy Decimal128 column directly.
     * Both Arrow and OffHeap store the unscaled integer as 16 bytes in little-endian two's complement.
     */
    static void copyDecimal128Column(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        long srcDataAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstDataAddr = offHeapVector.valuesNativeAddress();
        Platform.copyMemory(null, srcDataAddr, null, dstDataAddr, (long) numRows * 16);
        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Convert Decimal column from Arrow Decimal128 (16 bytes) to OffHeap DECIMAL64 (8 bytes).
     * For precision <= 18, the unscaled value fits in int64 — take the lower 8 bytes of LE representation.
     */
    static void convertDecimal64Column(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        long srcDataAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstDataAddr = offHeapVector.valuesNativeAddress();
        for (int i = 0; i < numRows; i++) {
            long value = Platform.getLong(null, srcDataAddr + 16L * i);
            Platform.putLong(null, dstDataAddr + 8L * i, value);
        }
        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Copy a variable-width column (STRING, VARCHAR, JSON, BINARY).
     * Arrow and OffHeap use identical offset (int32[n+1]) + data byte array format.
     */
    static void copyVariableWidthColumn(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        BaseVariableWidthVector varVector = (BaseVariableWidthVector) arrowVector;
        ArrowBuf offsetBuf = varVector.getOffsetBuffer();
        ArrowBuf dataBuf = varVector.getDataBuffer();
        long srcOffsetAddr = offsetBuf.memoryAddress();
        long srcDataAddr = dataBuf.memoryAddress();

        // Total data bytes = offset[numRows]
        int totalDataBytes = Platform.getInt(null, srcOffsetAddr + 4L * numRows);

        // Ensure child column has enough capacity for data bytes
        OffHeapColumnVector childColumn = offHeapVector.getChildColumn(0);
        childColumn.ensureCapacity(totalDataBytes);

        // Copy offset buffer (numRows + 1 int32 values)
        long dstOffsetAddr = offHeapVector.arrayOffsetNativeAddress();
        Platform.copyMemory(null, srcOffsetAddr, null, dstOffsetAddr, (long) (numRows + 1) * 4);

        // Copy data buffer to child column's data area
        long dstDataAddr = offHeapVector.arrayDataNativeAddress();
        if (totalDataBytes > 0) {
            Platform.copyMemory(null, srcDataAddr, null, dstDataAddr, totalDataBytes);
        }

        // Update child column state
        childColumn.setElementsAppended(totalDataBytes);

        // Convert null bitmap
        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Batch convert BOOLEAN column.
     * Arrow: 1 bit per value (bit-packed), 1 = true.
     * OffHeap: 1 byte per value, 1 = true.
     */
    static void batchConvertBoolean(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        long srcDataAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstDataAddr = offHeapVector.valuesNativeAddress();

        int fullBytes = numRows / 8;
        for (int i = 0; i < fullBytes; i++) {
            byte packed = Platform.getByte(null, srcDataAddr + i);
            for (int bit = 0; bit < 8; bit++) {
                Platform.putByte(null, dstDataAddr + (long) i * 8 + bit,
                        (byte) ((packed >> bit) & 1));
            }
        }
        int remaining = numRows % 8;
        if (remaining > 0) {
            byte packed = Platform.getByte(null, srcDataAddr + fullBytes);
            for (int bit = 0; bit < remaining; bit++) {
                Platform.putByte(null, dstDataAddr + (long) fullBytes * 8 + bit,
                        (byte) ((packed >> bit) & 1));
            }
        }

        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Batch convert DATE column.
     * Arrow DateDayVector: int32 epoch days (days since 1970-01-01).
     * OffHeap DATE: int32 Julian Day Number.
     * Conversion: julianDay = epochDays + 2440588
     */
    static void batchConvertDate(FieldVector arrowVector, OffHeapColumnVector offHeapVector, int numRows) {
        long srcAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstAddr = offHeapVector.valuesNativeAddress();

        for (int i = 0; i < numRows; i++) {
            int epochDays = Platform.getInt(null, srcAddr + 4L * i);
            Platform.putInt(null, dstAddr + 4L * i, epochDays + UNIX_EPOCH_JULIAN_DAY);
        }

        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    /**
     * Batch convert DATETIME/TIMESTAMP column.
     * Arrow: int64 epoch time (seconds/millis/micros/nanos).
     * OffHeap: int64 = julianDay << 40 | microsOfDay.
     * Uses ZoneId.systemDefault() to match OdpsColumnValue.getDateTime() behavior.
     */
    static void batchConvertTimestamp(FieldVector arrowVector, OffHeapColumnVector offHeapVector,
                                      int numRows) {
        TimeStampVector tsVector = (TimeStampVector) arrowVector;
        ArrowType.Timestamp tsType = (ArrowType.Timestamp) tsVector.getField().getType();

        long srcAddr = arrowVector.getDataBuffer().memoryAddress();
        long dstAddr = offHeapVector.valuesNativeAddress();

        // Use system default timezone to match original OdpsColumnValue.getDateTime() behavior
        ZoneId zone = ZoneId.systemDefault();
        ZoneRules rules = zone.getRules();
        boolean isFixedOffset = rules.isFixedOffset();
        long fixedOffsetMicros = 0;
        if (isFixedOffset) {
            fixedOffsetMicros = rules.getOffset(Instant.EPOCH).getTotalSeconds() * MICROS_PER_SECOND;
        }

        for (int i = 0; i < numRows; i++) {
            long epochTime = Platform.getLong(null, srcAddr + 8L * i);
            long epochMicros = toEpochMicros(epochTime, tsType);

            long localMicros;
            if (isFixedOffset) {
                localMicros = epochMicros + fixedOffsetMicros;
            } else {
                // Variable offset (DST) — compute per row
                long epochSec = Math.floorDiv(epochMicros, MICROS_PER_SECOND);
                long microsFrac = epochMicros - epochSec * MICROS_PER_SECOND;
                ZoneOffset offset = rules.getOffset(
                        Instant.ofEpochSecond(epochSec, microsFrac * 1000));
                localMicros = epochMicros + offset.getTotalSeconds() * MICROS_PER_SECOND;
            }

            long localDays = Math.floorDiv(localMicros, MICROS_PER_DAY);
            long microsOfDay = localMicros - localDays * MICROS_PER_DAY;
            int julianDay = (int) (localDays + UNIX_EPOCH_JULIAN_DAY);
            long encoded = ((long) julianDay << TIMESTAMP_BITS) | microsOfDay;
            Platform.putLong(null, dstAddr + 8L * i, encoded);
        }

        int numNulls = convertNullsFromVector(arrowVector, offHeapVector, numRows);
        offHeapVector.setElementsAppended(numRows);
        offHeapVector.setNumNulls(numNulls);
    }

    private static long toEpochMicros(long epochTime, ArrowType.Timestamp tsType) {
        switch (tsType.getUnit()) {
            case SECOND:
                return epochTime * MICROS_PER_SECOND;
            case MILLISECOND:
                return epochTime * 1000L;
            case MICROSECOND:
                return epochTime;
            case NANOSECOND:
                return epochTime / 1000L;
            default:
                throw new UnsupportedOperationException("Unsupported timestamp unit: " + tsType.getUnit());
        }
    }

    private static int convertNullsFromVector(FieldVector arrowVector, OffHeapColumnVector offHeapVector,
                                              int numRows) {
        ArrowBuf validityBuf = arrowVector.getValidityBuffer();
        return convertNulls(validityBuf.memoryAddress(), offHeapVector.nullsNativeAddress(), numRows);
    }

    private static int getBytesPerValue(FieldVector vector) {
        if (vector instanceof TinyIntVector) {
            return 1;
        }
        if (vector instanceof SmallIntVector) {
            return 2;
        }
        if (vector instanceof IntVector) {
            return 4;
        }
        if (vector instanceof BigIntVector) {
            return 8;
        }
        if (vector instanceof Float4Vector) {
            return 4;
        }
        if (vector instanceof Float8Vector) {
            return 8;
        }
        throw new UnsupportedOperationException(
                "Unsupported vector type for fixed-width copy: " + vector.getClass().getSimpleName());
    }
}
