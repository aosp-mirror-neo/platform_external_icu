/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.icu.test.charset;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.icu.testsharding.MainTestShard;

import com.android.icu.charset.CharsetFactory;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

/**
 * Tests {@code NativeConverter_encode} and {@code NativeConverter_decode} across stack-staged (<= 4
 * KiB per span) and {@code Get/Release<Type>ArrayElements} (> 4 KiB per span) paths, including
 * mixed-size spans, empty spans, non-zero slice offsets, overflow resumption, flush, and error
 * actions.
 */
@MainTestShard
@RunWith(JUnit4.class)
public class NativeConverterBufferTest {

    // Mirrors kStackBufferBytes in com_android_icu_charset_NativeConverter.cpp.
    private static final int STACK_BUFFER_BYTES = 4096;
    private static final int STACK_BUFFER_CHARS = STACK_BUFFER_BYTES / Character.BYTES;

    @Test
    public void testSmallSlicedEncodePreservesSentinels() {
        // Both spans <= 4 KiB (480 chars / ~880 bytes) hit stack-source + stack-target.
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 80);
        byte[] expectedBytes = payload.getBytes(StandardCharsets.UTF_8);

        int inSliceOffset = 20;
        int inPosition = 17;
        char[] inBacking = new char[payload.length() + 100];
        Arrays.fill(inBacking, 'Z');
        payload.getChars(0, payload.length(), inBacking, inSliceOffset + inPosition);
        CharBuffer inSliced =
                CharBuffer.wrap(inBacking, inSliceOffset, payload.length() + 40).slice();
        inSliced.position(inPosition);
        inSliced.limit(inPosition + payload.length());

        int outSliceOffset = 29;
        int outPosition = 13;
        int outStart = outSliceOffset + outPosition;
        byte[] outBacking = new byte[expectedBytes.length + 120];
        Arrays.fill(outBacking, (byte) 0x5A);
        ByteBuffer outSliced =
                ByteBuffer.wrap(outBacking, outSliceOffset, expectedBytes.length + 60).slice();
        outSliced.position(outPosition);
        outSliced.limit(outPosition + expectedBytes.length + 20);

        CharsetEncoder encoder = utf8.newEncoder();
        CoderResult encodeRes = encoder.encode(inSliced, outSliced, true);
        CoderResult flushRes = encoder.flush(outSliced);

        assertEquals(CoderResult.UNDERFLOW, encodeRes);
        assertEquals(CoderResult.UNDERFLOW, flushRes);
        assertEquals(inPosition + payload.length(), inSliced.position());
        assertEquals(outPosition + expectedBytes.length, outSliced.position());
        for (int i = 0; i < outStart; i++) {
            assertEquals((byte) 0x5A, outBacking[i]);
        }
        assertArrayEquals(
                expectedBytes,
                Arrays.copyOfRange(outBacking, outStart, outStart + expectedBytes.length));
        assertEquals((byte) 0x5A, outBacking[outStart + expectedBytes.length]);
    }

    @Test
    public void testSmallSlicedDecodePreservesSentinels() {
        // Both spans <= 4 KiB (~880 bytes / 490 chars) hit stack-source + stack-target.
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 80);
        byte[] inputBytes = payload.getBytes(StandardCharsets.UTF_8);

        int inSliceOffset = 29;
        int inPosition = 13;
        byte[] inBacking = new byte[inputBytes.length + 90];
        Arrays.fill(inBacking, (byte) 0x5A);
        System.arraycopy(inputBytes, 0, inBacking, inSliceOffset + inPosition, inputBytes.length);
        ByteBuffer inSliced =
                ByteBuffer.wrap(inBacking, inSliceOffset, inputBytes.length + 30).slice();
        inSliced.position(inPosition);
        inSliced.limit(inPosition + inputBytes.length);

        int outSliceOffset = 19;
        int outPosition = 11;
        int outStart = outSliceOffset + outPosition;
        char[] outBacking = new char[payload.length() + 90];
        Arrays.fill(outBacking, 'Q');
        CharBuffer outSliced =
                CharBuffer.wrap(outBacking, outSliceOffset, payload.length() + 50).slice();
        outSliced.position(outPosition);
        outSliced.limit(outPosition + payload.length() + 10);

        CharsetDecoder decoder = utf8.newDecoder();
        CoderResult decodeRes = decoder.decode(inSliced, outSliced, true);
        CoderResult flushRes = decoder.flush(outSliced);

        assertEquals(CoderResult.UNDERFLOW, decodeRes);
        assertEquals(CoderResult.UNDERFLOW, flushRes);
        assertEquals(inPosition + inputBytes.length, inSliced.position());
        assertEquals(outPosition + payload.length(), outSliced.position());
        assertEquals(payload, new String(outBacking, outStart, payload.length()));
        assertEquals('Q', outBacking[outStart - 1]);
        assertEquals('Q', outBacking[outStart + payload.length()]);
    }

    @Test
    public void testSmallSourceIntoLargeTargetSlicedBuffers() {
        // Mirrors InputStreamReader: small slice (<= 4 KiB) of a movable 8 KiB backing array into
        // a > 4 KiB target span (stack-source + elements-target).
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("012345\u00e9\u4e2d\uD83D\uDE00", 40);
        byte[] inputBytes = payload.getBytes(StandardCharsets.UTF_8);

        int decInOffset = 100;
        byte[] decInBacking = new byte[8192];
        Arrays.fill(decInBacking, (byte) 0x5A);
        System.arraycopy(inputBytes, 0, decInBacking, decInOffset, inputBytes.length);
        ByteBuffer decIn = ByteBuffer.wrap(decInBacking, decInOffset, inputBytes.length);

        int decOutSliceOffset = 17;
        int decOutPosition = 11;
        int decOutStart = decOutSliceOffset + decOutPosition;
        char[] decOutBacking = new char[8192];
        Arrays.fill(decOutBacking, 'Q');
        CharBuffer decOut = CharBuffer.wrap(decOutBacking, decOutSliceOffset, 6000).slice();
        decOut.position(decOutPosition);

        CharsetDecoder decoder = utf8.newDecoder();
        assertEquals(CoderResult.UNDERFLOW, decoder.decode(decIn, decOut, true));
        assertEquals(CoderResult.UNDERFLOW, decoder.flush(decOut));
        assertEquals(decInOffset + inputBytes.length, decIn.position());
        assertEquals(decOutPosition + payload.length(), decOut.position());
        assertEquals(payload, new String(decOutBacking, decOutStart, payload.length()));
        assertEquals('Q', decOutBacking[decOutStart - 1]);
        assertEquals('Q', decOutBacking[decOutStart + payload.length()]);

        int encInOffset = 50;
        char[] encInBacking = new char[4096];
        Arrays.fill(encInBacking, 'Z');
        payload.getChars(0, payload.length(), encInBacking, encInOffset);
        CharBuffer encIn = CharBuffer.wrap(encInBacking, encInOffset, payload.length());

        int encOutSliceOffset = 23;
        int encOutPosition = 9;
        int encOutStart = encOutSliceOffset + encOutPosition;
        byte[] encOutBacking = new byte[8192];
        Arrays.fill(encOutBacking, (byte) 0x5A);
        ByteBuffer encOut = ByteBuffer.wrap(encOutBacking, encOutSliceOffset, 6000).slice();
        encOut.position(encOutPosition);

        CharsetEncoder encoder = utf8.newEncoder();
        assertEquals(CoderResult.UNDERFLOW, encoder.encode(encIn, encOut, true));
        assertEquals(CoderResult.UNDERFLOW, encoder.flush(encOut));
        assertEquals(encInOffset + payload.length(), encIn.position());
        assertEquals(encOutPosition + inputBytes.length, encOut.position());
        assertArrayEquals(
                inputBytes,
                Arrays.copyOfRange(encOutBacking, encOutStart, encOutStart + inputBytes.length));
        assertEquals((byte) 0x5A, encOutBacking[encOutStart - 1]);
        assertEquals((byte) 0x5A, encOutBacking[encOutStart + inputBytes.length]);
    }

    @Test
    public void testLargeSourceIntoSmallTargetSlicedBuffers() {
        // Reverse mixed quadrant: > 4 KiB source span into <= 4 KiB sliced target span with
        // non-zero arrayOffset + position and untouched sentinels (elements-source + stack-target).
        Charset utf8 = CharsetFactory.create("UTF-8");
        int largeLen = STACK_BUFFER_BYTES + 256;
        byte[] largeAsciiBytes = new byte[largeLen];
        Arrays.fill(largeAsciiBytes, (byte) 'a');

        int decInSliceOffset = 15;
        int decInPosition = 7;
        byte[] decInBacking = new byte[decInSliceOffset + decInPosition + largeLen + 32];
        Arrays.fill(decInBacking, (byte) 0x5A);
        System.arraycopy(
                largeAsciiBytes, 0, decInBacking, decInSliceOffset + decInPosition, largeLen);
        ByteBuffer decIn =
                ByteBuffer.wrap(decInBacking, decInSliceOffset, decInPosition + largeLen).slice();
        decIn.position(decInPosition);

        int decOutCap = 256;
        int decOutSliceOffset = 19;
        int decOutPosition = 11;
        int decOutStart = decOutSliceOffset + decOutPosition;
        char[] decOutBacking = new char[decOutStart + decOutCap + 32];
        Arrays.fill(decOutBacking, 'Q');
        CharBuffer decOut =
                CharBuffer.wrap(decOutBacking, decOutSliceOffset, decOutPosition + decOutCap)
                        .slice();
        decOut.position(decOutPosition);

        CharsetDecoder decoder = utf8.newDecoder();
        assertEquals(CoderResult.OVERFLOW, decoder.decode(decIn, decOut, false));
        assertEquals(decInPosition + decOutCap, decIn.position());
        assertEquals(decOutPosition + decOutCap, decOut.position());
        assertEquals(
                repeatPattern("a", decOutCap), new String(decOutBacking, decOutStart, decOutCap));
        assertEquals('Q', decOutBacking[decOutStart - 1]);
        assertEquals('Q', decOutBacking[decOutStart + decOutCap]);

        int largeCharLen = STACK_BUFFER_CHARS + 256;
        char[] largeAsciiChars = new char[largeCharLen];
        Arrays.fill(largeAsciiChars, 'b');

        int encInSliceOffset = 13;
        int encInPosition = 5;
        char[] encInBacking = new char[encInSliceOffset + encInPosition + largeCharLen + 32];
        Arrays.fill(encInBacking, 'Z');
        System.arraycopy(
                largeAsciiChars, 0, encInBacking, encInSliceOffset + encInPosition, largeCharLen);
        CharBuffer encIn =
                CharBuffer.wrap(encInBacking, encInSliceOffset, encInPosition + largeCharLen)
                        .slice();
        encIn.position(encInPosition);

        int encOutCap = 256;
        int encOutSliceOffset = 23;
        int encOutPosition = 9;
        int encOutStart = encOutSliceOffset + encOutPosition;
        byte[] encOutBacking = new byte[encOutStart + encOutCap + 32];
        Arrays.fill(encOutBacking, (byte) 0x5A);
        ByteBuffer encOut =
                ByteBuffer.wrap(encOutBacking, encOutSliceOffset, encOutPosition + encOutCap)
                        .slice();
        encOut.position(encOutPosition);

        CharsetEncoder encoder = utf8.newEncoder();
        assertEquals(CoderResult.OVERFLOW, encoder.encode(encIn, encOut, false));
        assertEquals(encInPosition + encOutCap, encIn.position());
        assertEquals(encOutPosition + encOutCap, encOut.position());
        byte[] expectedChunk = new byte[encOutCap];
        Arrays.fill(expectedChunk, (byte) 'b');
        assertArrayEquals(
                expectedChunk,
                Arrays.copyOfRange(encOutBacking, encOutStart, encOutStart + encOutCap));
        assertEquals((byte) 0x5A, encOutBacking[encOutStart - 1]);
        assertEquals((byte) 0x5A, encOutBacking[encOutStart + encOutCap]);
    }

    @Test
    public void testLargeSlicedBuffersPreserveSentinels() {
        // Both spans > 4 KiB (6,000 chars / 9,000 bytes) hit elements-source + elements-target.
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("012345\u00e9\u4e2d\uD83D\uDE00", 600);
        byte[] expectedBytes = payload.getBytes(StandardCharsets.UTF_8);

        int inSliceOffset = 20;
        int inPosition = 17;
        char[] inBacking = new char[payload.length() + 100];
        Arrays.fill(inBacking, 'Z');
        payload.getChars(0, payload.length(), inBacking, inSliceOffset + inPosition);
        CharBuffer inSliced =
                CharBuffer.wrap(inBacking, inSliceOffset, payload.length() + 40).slice();
        inSliced.position(inPosition);
        inSliced.limit(inPosition + payload.length());

        int outSliceOffset = 29;
        int outPosition = 13;
        int outStart = outSliceOffset + outPosition;
        byte[] outBacking = new byte[expectedBytes.length + 120];
        Arrays.fill(outBacking, (byte) 0x5A);
        ByteBuffer outSliced =
                ByteBuffer.wrap(outBacking, outSliceOffset, expectedBytes.length + 60).slice();
        outSliced.position(outPosition);
        outSliced.limit(outPosition + expectedBytes.length + 20);

        CharsetEncoder encoder = utf8.newEncoder();
        assertEquals(CoderResult.UNDERFLOW, encoder.encode(inSliced, outSliced, true));
        assertEquals(CoderResult.UNDERFLOW, encoder.flush(outSliced));
        assertEquals(inPosition + payload.length(), inSliced.position());
        assertEquals(outPosition + expectedBytes.length, outSliced.position());
        assertEquals((byte) 0x5A, outBacking[outStart - 1]);
        assertArrayEquals(
                expectedBytes,
                Arrays.copyOfRange(outBacking, outStart, outStart + expectedBytes.length));
        assertEquals((byte) 0x5A, outBacking[outStart + expectedBytes.length]);

        ByteBuffer decIn =
                ByteBuffer.wrap(outBacking, outSliceOffset, expectedBytes.length + 20).slice();
        decIn.position(outPosition);
        decIn.limit(outPosition + expectedBytes.length);

        int decOutSliceOffset = 19;
        int decOutPosition = 11;
        int decOutStart = decOutSliceOffset + decOutPosition;
        char[] decOutBacking = new char[payload.length() + 90];
        Arrays.fill(decOutBacking, 'Q');
        CharBuffer decOut =
                CharBuffer.wrap(decOutBacking, decOutSliceOffset, payload.length() + 50).slice();
        decOut.position(decOutPosition);
        decOut.limit(decOutPosition + payload.length() + 10);

        CharsetDecoder decoder = utf8.newDecoder();
        assertEquals(CoderResult.UNDERFLOW, decoder.decode(decIn, decOut, true));
        assertEquals(CoderResult.UNDERFLOW, decoder.flush(decOut));
        assertEquals(outPosition + expectedBytes.length, decIn.position());
        assertEquals(decOutPosition + payload.length(), decOut.position());
        assertEquals(payload, new String(decOutBacking, decOutStart, payload.length()));
        assertEquals('Q', decOutBacking[decOutStart - 1]);
        assertEquals('Q', decOutBacking[decOutStart + payload.length()]);
    }

    @Test
    public void testEmptySourceAndTargetSpans() throws Exception {
        Charset utf8 = CharsetFactory.create("UTF-8");

        // Flush with empty [0, 0) source into [0, 0) and non-zero [k, k) empty target buffers.
        ByteBuffer zeroOutBytes = ByteBuffer.allocate(0);
        CharsetEncoder emptyEnc = utf8.newEncoder();
        assertEquals(
                CoderResult.UNDERFLOW, emptyEnc.encode(CharBuffer.allocate(0), zeroOutBytes, true));
        assertEquals(CoderResult.UNDERFLOW, emptyEnc.flush(zeroOutBytes));

        CharBuffer zeroOutChars = CharBuffer.allocate(0);
        CharsetDecoder emptyDec = utf8.newDecoder();
        assertEquals(
                CoderResult.UNDERFLOW, emptyDec.decode(ByteBuffer.allocate(0), zeroOutChars, true));
        assertEquals(CoderResult.UNDERFLOW, emptyDec.flush(zeroOutChars));

        // Non-empty input into [0, 0) and non-zero [k, k) empty target buffers: ASCII overflows.
        byte[] fullBytes = new byte[16];
        ByteBuffer fullOutBytes = ByteBuffer.wrap(fullBytes, 4, 8).slice();
        fullOutBytes.position(fullOutBytes.limit());
        for (ByteBuffer emptyTarget : new ByteBuffer[] {ByteBuffer.allocate(0), fullOutBytes}) {
            CharBuffer in = CharBuffer.wrap("a");
            assertEquals(CoderResult.OVERFLOW, utf8.newEncoder().encode(in, emptyTarget, false));
            assertEquals(0, in.position());
        }

        char[] fullChars = new char[16];
        CharBuffer fullOutChars = CharBuffer.wrap(fullChars, 4, 8).slice();
        fullOutChars.position(fullOutChars.limit());
        for (CharBuffer emptyTarget : new CharBuffer[] {CharBuffer.allocate(0), fullOutChars}) {
            ByteBuffer in = ByteBuffer.wrap(new byte[] {'a'});
            assertEquals(CoderResult.OVERFLOW, utf8.newDecoder().decode(in, emptyTarget, false));
            assertEquals(0, in.position());
        }

        // Partial multi-unit input consumed with 0 output written exercises both stack-target
        // (skipping Set*ArrayRegion when written == 0) and large elements-target (releasing with
        // JNI_ABORT when written == 0), then completes cleanly on the next call.
        for (int outCap : new int[] {8, STACK_BUFFER_BYTES + 64}) {
            CharsetEncoder splitEnc = utf8.newEncoder();
            CharBuffer hiSurrogate = CharBuffer.wrap(new char[] {'\uD83D'});
            ByteBuffer encOut = ByteBuffer.allocate(outCap);
            assertEquals(CoderResult.UNDERFLOW, splitEnc.encode(hiSurrogate, encOut, false));
            assertEquals(1, hiSurrogate.position());
            assertEquals(0, encOut.position());
            assertEquals(
                    CoderResult.UNDERFLOW,
                    splitEnc.encode(CharBuffer.wrap(new char[] {'\uDE00'}), encOut, true));
            assertEquals(CoderResult.UNDERFLOW, splitEnc.flush(encOut));
            encOut.flip();
            assertArrayEquals(
                    "\uD83D\uDE00".getBytes(StandardCharsets.UTF_8), toRemainingBytes(encOut));
        }

        for (int outCap : new int[] {8, STACK_BUFFER_CHARS + 64}) {
            CharsetDecoder splitDec = utf8.newDecoder();
            ByteBuffer euroLead = ByteBuffer.wrap(new byte[] {(byte) 0xE2});
            CharBuffer decOut = CharBuffer.allocate(outCap);
            assertEquals(CoderResult.UNDERFLOW, splitDec.decode(euroLead, decOut, false));
            assertEquals(1, euroLead.position());
            assertEquals(0, decOut.position());
            assertEquals(
                    CoderResult.UNDERFLOW,
                    splitDec.decode(
                            ByteBuffer.wrap(new byte[] {(byte) 0x82, (byte) 0xAC}), decOut, true));
            assertEquals(CoderResult.UNDERFLOW, splitDec.flush(decOut));
            decOut.flip();
            assertEquals("\u20AC", decOut.toString());
        }

        // Stateful ISO-2022-JP flush needs bytes to emit the closing shift sequence, so flushing
        // into an empty [0, 0) target returns OVERFLOW without corrupting subsequent flushes.
        Charset iso2022jp = CharsetFactory.create("ISO-2022-JP");
        CharsetEncoder jpEnc = iso2022jp.newEncoder();
        ByteBuffer jpOut = ByteBuffer.allocate(32);
        assertEquals(CoderResult.UNDERFLOW, jpEnc.encode(CharBuffer.wrap("\u65e5"), jpOut, true));
        assertEquals(CoderResult.OVERFLOW, jpEnc.flush(ByteBuffer.allocate(0)));
        assertEquals(CoderResult.UNDERFLOW, jpEnc.flush(jpOut));
        jpOut.flip();
        assertEquals("\u65e5", iso2022jp.newDecoder().decode(jpOut).toString());
    }

    @Test
    public void testExactStackThresholdBoundariesEncodeAndDecode() {
        Charset utf8 = CharsetFactory.create("UTF-8");

        // Straddle kStackBufferBytes = 4096 B on both source and target for encode.
        for (int inLen :
                new int[] {STACK_BUFFER_CHARS - 1, STACK_BUFFER_CHARS, STACK_BUFFER_CHARS + 1}) {
            char[] src = new char[inLen];
            Arrays.fill(src, 'a');
            byte[] expected = new String(src).getBytes(StandardCharsets.UTF_8);
            for (int outCap :
                    new int[] {
                        STACK_BUFFER_BYTES - 1, STACK_BUFFER_BYTES, STACK_BUFFER_BYTES + 1
                    }) {
                byte[] actual = encodeAll(utf8.newEncoder(), CharBuffer.wrap(src), outCap);
                assertArrayEquals("inLen=" + inLen + ", outCap=" + outCap, expected, actual);
            }
        }

        // Straddle kStackBufferBytes = 4096 B on both source and target for decode.
        for (int inLen :
                new int[] {STACK_BUFFER_BYTES - 1, STACK_BUFFER_BYTES, STACK_BUFFER_BYTES + 1}) {
            byte[] src = new byte[inLen];
            Arrays.fill(src, (byte) 'b');
            String expected = new String(src, StandardCharsets.UTF_8);
            for (int outCap :
                    new int[] {
                        STACK_BUFFER_CHARS - 1, STACK_BUFFER_CHARS, STACK_BUFFER_CHARS + 1
                    }) {
                String actual = decodeAll(utf8.newDecoder(), ByteBuffer.wrap(src), outCap);
                assertEquals("inLen=" + inLen + ", outCap=" + outCap, expected, actual);
            }
        }
    }

    @Test
    public void testEncodeOverflowResumptionAcrossTargetSizes() {
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 500);
        byte[] expectedBytes = payload.getBytes(StandardCharsets.UTF_8);

        for (int outCap : new int[] {4, 17, 4095, 4096, 4097}) {
            byte[] actual = encodeAll(utf8.newEncoder(), CharBuffer.wrap(payload), outCap);
            assertArrayEquals("Encoded bytes mismatch for outCap=" + outCap, expectedBytes, actual);
        }
    }

    @Test
    public void testDecodeOverflowResumptionAcrossTargetSizes() {
        Charset utf8 = CharsetFactory.create("UTF-8");
        String payload = repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 500);
        byte[] inputBytes = payload.getBytes(StandardCharsets.UTF_8);

        for (int outCap : new int[] {2, 13, 2047, 2048, 2049}) {
            String actual = decodeAll(utf8.newDecoder(), ByteBuffer.wrap(inputBytes), outCap);
            assertEquals("Decoded string mismatch for outCap=" + outCap, payload, actual);
        }
    }

    @Test
    public void testDirectByteBufferSmallAndLargeRoundTrip() {
        Charset utf8 = CharsetFactory.create("UTF-8");
        for (String payload :
                new String[] {
                    repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 20),
                    repeatPattern("ab\u00e9\u4e2d\uD83D\uDE00", 500)
                }) {
            byte[] expectedBytes = payload.getBytes(StandardCharsets.UTF_8);
            ByteBuffer directBytes = ByteBuffer.allocateDirect(expectedBytes.length + 64);

            CharsetEncoder encoder = utf8.newEncoder();
            assertEquals(
                    CoderResult.UNDERFLOW,
                    encoder.encode(CharBuffer.wrap(payload), directBytes, true));
            assertEquals(CoderResult.UNDERFLOW, encoder.flush(directBytes));
            directBytes.flip();
            assertEquals(expectedBytes.length, directBytes.remaining());

            CharBuffer decoded = CharBuffer.allocate(payload.length() + 16);
            CharsetDecoder decoder = utf8.newDecoder();
            assertEquals(CoderResult.UNDERFLOW, decoder.decode(directBytes, decoded, true));
            assertEquals(CoderResult.UNDERFLOW, decoder.flush(decoded));
            decoded.flip();
            assertEquals(payload, decoded.toString());
        }
    }

    @Test
    public void testLargeMultiCharsetRoundTrip() throws Exception {
        String unicodePayload = buildLargeUnicodePayload();
        for (String name : new String[] {"UTF-8", "UTF-16BE", "UTF-16LE", "UTF-16", "UTF-32"}) {
            Charset cs = CharsetFactory.create(name);
            ByteBuffer encoded = cs.newEncoder().encode(CharBuffer.wrap(unicodePayload));
            assertTrue(name + " encoded size should exceed 8 KiB", encoded.remaining() > 8192);
            CharBuffer decoded = cs.newDecoder().decode(encoded);
            assertEquals(name + " round-trip mismatch", unicodePayload, decoded.toString());
        }

        // Stateful and legacy multi-byte charsets.
        String jpPayload = buildLargeJapanesePayload();
        for (String name : new String[] {"Shift_JIS", "ISO-2022-JP"}) {
            Charset cs = CharsetFactory.create(name);
            ByteBuffer encoded = cs.newEncoder().encode(CharBuffer.wrap(jpPayload));
            assertTrue(name + " encoded size should exceed 8 KiB", encoded.remaining() > 8192);
            CharBuffer decoded = cs.newDecoder().decode(encoded);
            assertEquals(name + " round-trip mismatch", jpPayload, decoded.toString());
        }
    }

    @Test
    public void testBoundaryStraddlingSurrogatesAndMultibyteUtf8() throws Exception {
        Charset utf8 = CharsetFactory.create("UTF-8");

        char[] chars = new char[6200];
        Arrays.fill(chars, 'a');
        chars[2047] = '\uD83D';
        chars[2048] = '\uDE00';
        chars[4095] = '\uD83D';
        chars[4096] = '\uDE80';
        String input = new String(chars);

        ByteBuffer encoded = utf8.newEncoder().encode(CharBuffer.wrap(input));
        assertEquals(6200 - 4 + 8, encoded.remaining());
        assertEquals(input, utf8.newDecoder().decode(encoded.duplicate()).toString());

        byte[] raw = new byte[9000];
        Arrays.fill(raw, (byte) 'x');
        // 4-byte emoji U+1F600 (F0 9F 98 80) straddling 4096 (at 4094..4097).
        raw[4094] = (byte) 0xF0;
        raw[4095] = (byte) 0x9F;
        raw[4096] = (byte) 0x98;
        raw[4097] = (byte) 0x80;
        // 3-byte U+4E2D (E4 B8 AD) straddling 8192 (at 8191..8193).
        raw[8191] = (byte) 0xE4;
        raw[8192] = (byte) 0xB8;
        raw[8193] = (byte) 0xAD;
        // Surrogate pair landing at output char indices 2047..2048.
        raw[2047] = (byte) 0xF0;
        raw[2048] = (byte) 0x9F;
        raw[2049] = (byte) 0x98;
        raw[2050] = (byte) 0x80;

        CharBuffer decoded = utf8.newDecoder().decode(ByteBuffer.wrap(raw));
        String decodedStr = decoded.toString();
        assertEquals('\uD83D', decodedStr.charAt(2047));
        assertEquals('\uDE00', decodedStr.charAt(2048));
        ByteBuffer reencoded = utf8.newEncoder().encode(CharBuffer.wrap(decodedStr));
        assertArrayEquals(raw, toRemainingBytes(reencoded));
    }

    @Test
    public void testMalformedInputReportAndReplaceOnSmallStackPath() {
        Charset utf8 = CharsetFactory.create("UTF-8");

        // Unpaired high surrogate within a <= 4 KiB stack-buffered encode span.
        char[] badChars = new char[512];
        Arrays.fill(badChars, 'a');
        badChars[250] = '\uD83D';
        badChars[251] = 'A';

        CharsetEncoder reportEnc =
                utf8.newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer inChars = CharBuffer.wrap(badChars);
        ByteBuffer outBytes = ByteBuffer.allocate(1024);
        CoderResult encRes = reportEnc.encode(inChars, outBytes, true);
        assertTrue("Expected malformed, got " + encRes, encRes.isMalformed());
        assertEquals(1, encRes.length());
        assertEquals(250, inChars.position());
        assertEquals(250, outBytes.position());

        CharsetEncoder replaceEnc = utf8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE);
        ByteBuffer outReplace = ByteBuffer.allocate(1024);
        assertEquals(
                CoderResult.UNDERFLOW,
                replaceEnc.encode(CharBuffer.wrap(badChars), outReplace, true));
        assertEquals(CoderResult.UNDERFLOW, replaceEnc.flush(outReplace));
        outReplace.flip();
        assertEquals(512, outReplace.remaining());
        assertEquals((byte) '?', outReplace.get(250));
        assertEquals((byte) 'A', outReplace.get(251));

        // Truncated 3-byte UTF-8 sequence within a <= 4 KiB stack-buffered decode span.
        byte[] badBytes = new byte[512];
        Arrays.fill(badBytes, (byte) 'b');
        badBytes[250] = (byte) 0xE2;
        badBytes[251] = (byte) 0x82;
        badBytes[252] = (byte) 'A';

        CharsetDecoder reportDec =
                utf8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer inBytes = ByteBuffer.wrap(badBytes);
        CharBuffer outChars = CharBuffer.allocate(512);
        CoderResult decRes = reportDec.decode(inBytes, outChars, true);
        assertTrue("Expected malformed, got " + decRes, decRes.isMalformed());
        assertEquals(2, decRes.length());
        // Accept both pre-existing (252) and fixed (250, b/592101334) decoder error positions so
        // this CTS test stays compatible across com.android.icu.fix_charset_coder_error_positions.
        // Exact stack vs elements parity is asserted in
        // testMalformedInputReportAndReplaceOnLargeElementsPath.
        assertTrue(
                "Unexpected malformed input position: " + inBytes.position(),
                inBytes.position() == 250 || inBytes.position() == 252);
        assertEquals(250, outChars.position());

        CharsetDecoder ignoreDec = utf8.newDecoder().onMalformedInput(CodingErrorAction.IGNORE);
        CharBuffer outIgnore = CharBuffer.allocate(512);
        assertEquals(
                CoderResult.UNDERFLOW,
                ignoreDec.decode(ByteBuffer.wrap(badBytes), outIgnore, true));
        assertEquals(CoderResult.UNDERFLOW, ignoreDec.flush(outIgnore));
        outIgnore.flip();
        assertEquals(512 - 2, outIgnore.remaining());
        assertEquals('A', outIgnore.charAt(250));
    }

    @Test
    public void testMalformedInputReportAndReplaceOnLargeElementsPath() {
        Charset utf8 = CharsetFactory.create("UTF-8");

        char[] badChars = new char[2100];
        Arrays.fill(badChars, 'a');
        badChars[2047] = '\uD83D';
        badChars[2048] = 'A';

        CharsetEncoder reportEnc =
                utf8.newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer inChars = CharBuffer.wrap(badChars);
        ByteBuffer outBytes = ByteBuffer.allocate(5000);
        CoderResult encRes = reportEnc.encode(inChars, outBytes, true);
        assertTrue("Expected malformed, got " + encRes, encRes.isMalformed());
        assertEquals(1, encRes.length());
        assertEquals(2047, inChars.position());
        assertEquals(2047, outBytes.position());

        CharsetEncoder replaceEnc = utf8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE);
        ByteBuffer outReplace = ByteBuffer.allocate(5000);
        assertEquals(
                CoderResult.UNDERFLOW,
                replaceEnc.encode(CharBuffer.wrap(badChars), outReplace, true));
        assertEquals(CoderResult.UNDERFLOW, replaceEnc.flush(outReplace));
        outReplace.flip();
        assertEquals(2100, outReplace.remaining());
        assertEquals((byte) '?', outReplace.get(2047));
        assertEquals((byte) 'A', outReplace.get(2048));

        byte[] badBytes = new byte[4200];
        Arrays.fill(badBytes, (byte) 'b');
        badBytes[4094] = (byte) 0xE2;
        badBytes[4095] = (byte) 0x82;
        badBytes[4096] = (byte) 'A';

        CharsetDecoder reportDec =
                utf8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer inBytes = ByteBuffer.wrap(badBytes);
        CharBuffer outChars = CharBuffer.allocate(5000);
        CoderResult decRes = reportDec.decode(inBytes, outChars, true);
        assertTrue("Expected malformed, got " + decRes, decRes.isMalformed());
        assertEquals(2, decRes.length());
        // Accept both pre-existing (4096) and fixed (4094, b/592101334) positions, and verify
        // exact relative parity against the <= 4 KiB stack-buffered decode path.
        assertTrue(
                "Unexpected malformed input position: " + inBytes.position(),
                inBytes.position() == 4094 || inBytes.position() == 4096);
        assertEquals(4094, outChars.position());
        byte[] smallBad = new byte[512];
        Arrays.fill(smallBad, (byte) 'b');
        smallBad[250] = (byte) 0xE2;
        smallBad[251] = (byte) 0x82;
        smallBad[252] = (byte) 'A';
        ByteBuffer smallIn = ByteBuffer.wrap(smallBad);
        CoderResult smallDecRes =
                utf8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .decode(smallIn, CharBuffer.allocate(512), true);
        assertEquals(decRes, smallDecRes);
        assertEquals(smallIn.position() - 250, inBytes.position() - 4094);

        CharsetDecoder ignoreDec = utf8.newDecoder().onMalformedInput(CodingErrorAction.IGNORE);
        CharBuffer outIgnore = CharBuffer.allocate(5000);
        assertEquals(
                CoderResult.UNDERFLOW,
                ignoreDec.decode(ByteBuffer.wrap(badBytes), outIgnore, true));
        assertEquals(CoderResult.UNDERFLOW, ignoreDec.flush(outIgnore));
        outIgnore.flip();
        assertEquals(4200 - 2, outIgnore.remaining());
        assertEquals('A', outIgnore.charAt(4094));
    }

    @Test
    public void testFlushTruncatedTrailingSequenceOnSmallAndLargeTarget() {
        Charset utf8 = CharsetFactory.create("UTF-8");

        for (int outCap : new int[] {128, 5000}) {
            byte[] trailingTruncated = new byte[65];
            Arrays.fill(trailingTruncated, (byte) 'c');
            trailingTruncated[64] = (byte) 0xE2;

            CharsetDecoder decoder = utf8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
            CharBuffer out = CharBuffer.allocate(outCap);
            assertEquals(
                    CoderResult.UNDERFLOW,
                    decoder.decode(ByteBuffer.wrap(trailingTruncated), out, true));
            assertEquals(64, out.position());

            // Flush passes an empty [0, 0) source span and exercises small (stack) vs large
            // (elements) target staging.
            CoderResult flushRes = decoder.flush(out);
            assertTrue(
                    "Expected malformed on flush for outCap=" + outCap + ", got " + flushRes,
                    flushRes.isMalformed());
            assertEquals(1, flushRes.length());
            assertEquals(64, out.position());
        }
    }

    /**
     * Feeds the same input in the same random pieces twice: once with target spans fitting in the 4
     * KiB stack buffer and once with target spans exceeding 4 KiB (forcing {@code
     * Get/Release<Type>ArrayElements}), including final {@code flush()}. Every {@code CoderResult},
     * consumed count, and emitted output must match identically.
     */
    @Test
    public void testStackAndElementsTargetPathsGiveIdenticalResults() {
        Random random = new Random(589927702L);
        // ISO-2022-JP is excluded: decoding random bytes with it can throw
        // CoderMalfunctionError (U_ILLEGAL_ESCAPE_SEQUENCE) on either path.
        String[] charsetNames = {
            "UTF-8",
            "UTF-16LE",
            "ISO-8859-1",
            "US-ASCII",
            "Shift_JIS",
            "GBK",
            "windows-1252",
            "EUC-KR"
        };
        CodingErrorAction[] actions = {
            CodingErrorAction.REPORT, CodingErrorAction.REPLACE, CodingErrorAction.IGNORE
        };

        for (int iteration = 0; iteration < 400; iteration++) {
            Charset cs = CharsetFactory.create(charsetNames[iteration % charsetNames.length]);
            CodingErrorAction action = actions[random.nextInt(actions.length)];

            byte[] bytes = buildRandomBytes(random, cs);
            long decodeSeed = random.nextLong();
            assertEquals(
                    cs + " " + action,
                    transcode(cs, action, bytes, null, false, decodeSeed),
                    transcode(cs, action, bytes, null, true, decodeSeed));

            char[] chars = buildRandomChars(random, action);
            long encodeSeed = random.nextLong();
            assertEquals(
                    cs + " " + action,
                    transcode(cs, action, null, chars, false, encodeSeed),
                    transcode(cs, action, null, chars, true, encodeSeed));
        }
    }

    private static byte[] toRemainingBytes(ByteBuffer buf) {
        byte[] result = new byte[buf.remaining()];
        buf.get(result);
        return result;
    }

    private static String buildLargeUnicodePayload() {
        StringBuilder sb = new StringBuilder(16_384);
        for (int i = 0; i < 600; i++) {
            sb.append("ascii-").append(i).append(':');
            sb.append("\u00e9\u03b1\u0416");
            sb.append("\u4e2d\u6587\u3042");
            sb.append("\uD83D\uDE00\uD83D\uDE80");
        }
        return sb.toString();
    }

    private static String buildLargeJapanesePayload() {
        StringBuilder jp = new StringBuilder(12_000);
        for (int i = 0; i < 1000; i++) {
            jp.append("abc").append(i % 10).append("\u3042\u3044\u65e5\u672c\u8a9e");
        }
        return jp.toString();
    }

    private static byte[] buildRandomBytes(Random random, Charset cs) {
        byte[] bytes = new byte[1 + random.nextInt(3000)];
        random.nextBytes(bytes);
        if (random.nextBoolean()) {
            byte[] text = randomText(random, bytes.length).getBytes(cs);
            System.arraycopy(text, 0, bytes, 0, Math.min(text.length, bytes.length));
        }
        return bytes;
    }

    private static char[] buildRandomChars(Random random, CodingErrorAction action) {
        char[] chars = randomText(random, 1 + random.nextInt(2000)).toCharArray();
        if (CodingErrorAction.REPORT.equals(action) && random.nextInt(4) == 0) {
            // Unpaired surrogate. Not used with IGNORE or REPLACE: when the surrogate is the last
            // char of a piece, the reported error length includes input from the previous call,
            // and CharsetEncoder moves the position past the limit.
            chars[random.nextInt(chars.length)] = '\uD800';
        }
        return chars;
    }

    private static String repeatPattern(String pattern, int count) {
        StringBuilder sb = new StringBuilder(pattern.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(pattern);
        }
        return sb.toString();
    }

    private static byte[] encodeAll(CharsetEncoder encoder, CharBuffer in, int outCap) {
        ByteBuffer out = ByteBuffer.allocate(outCap);
        byte[] collected = new byte[Math.max(16, in.remaining() * 4)];
        int pos = 0;
        while (true) {
            CoderResult cr = encoder.encode(in, out, true);
            out.flip();
            int n = out.remaining();
            if (pos + n > collected.length) {
                collected = Arrays.copyOf(collected, Math.max(collected.length * 2, pos + n));
            }
            out.get(collected, pos, n);
            pos += n;
            out.clear();
            if (cr.isUnderflow()) {
                break;
            }
            assertTrue("Expected OVERFLOW for outCap=" + outCap + ", got " + cr, cr.isOverflow());
        }
        while (true) {
            CoderResult cr = encoder.flush(out);
            out.flip();
            int n = out.remaining();
            if (pos + n > collected.length) {
                collected = Arrays.copyOf(collected, Math.max(collected.length * 2, pos + n));
            }
            out.get(collected, pos, n);
            pos += n;
            out.clear();
            if (cr.isUnderflow()) {
                break;
            }
            assertTrue(
                    "Expected OVERFLOW on flush for outCap=" + outCap + ", got " + cr,
                    cr.isOverflow());
        }
        return Arrays.copyOf(collected, pos);
    }

    private static String decodeAll(CharsetDecoder decoder, ByteBuffer in, int outCap) {
        CharBuffer out = CharBuffer.allocate(outCap);
        StringBuilder collected = new StringBuilder(in.remaining());
        while (true) {
            CoderResult cr = decoder.decode(in, out, true);
            out.flip();
            collected.append(out);
            out.clear();
            if (cr.isUnderflow()) {
                break;
            }
            assertTrue("Expected OVERFLOW for outCap=" + outCap + ", got " + cr, cr.isOverflow());
        }
        while (true) {
            CoderResult cr = decoder.flush(out);
            out.flip();
            collected.append(out);
            out.clear();
            if (cr.isUnderflow()) {
                break;
            }
            assertTrue(
                    "Expected OVERFLOW on flush for outCap=" + outCap + ", got " + cr,
                    cr.isOverflow());
        }
        return collected.toString();
    }

    private static String randomText(Random random, int length) {
        StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            switch (random.nextInt(6)) {
                case 0 -> sb.append((char) (0x80 + random.nextInt(0x780)));
                case 1 -> sb.append((char) (0x3040 + random.nextInt(0x60)));
                case 2 -> sb.append((char) (0x4E00 + random.nextInt(0x1000)));
                case 3 -> sb.append("\uD83D\uDE00");
                default -> sb.append((char) (0x20 + random.nextInt(0x5F)));
            }
        }
        if (Character.isHighSurrogate(sb.charAt(length - 1))) {
            sb.setCharAt(length - 1, 'x');
        }
        return sb.substring(0, length);
    }

    /**
     * Decodes {@code bytesIn} or encodes {@code charsIn} in random pieces of 1 to 64 elements at
     * random offsets, followed by {@code flush()}, returning a transcript of every emitted output
     * and {@code CoderResult}.
     */
    private static String transcode(
            Charset cs,
            CodingErrorAction action,
            byte[] bytesIn,
            char[] charsIn,
            boolean elementsTargetPath,
            long seed) {
        Random pieces = new Random(seed);
        StringBuilder transcript = new StringBuilder();
        boolean decode = bytesIn != null;
        int inputLength = decode ? bytesIn.length : charsIn.length;
        CharsetDecoder decoder =
                decode
                        ? cs.newDecoder().onMalformedInput(action).onUnmappableCharacter(action)
                        : null;
        CharsetEncoder encoder =
                decode
                        ? null
                        : cs.newEncoder().onMalformedInput(action).onUnmappableCharacter(action);
        // 1024 elements fits in the 4 KiB stack buffer; 4097 exceeds it for both byte[] and char[].
        int outLength = elementsTargetPath ? 4097 : 1024;
        int position = 0;
        int steps = 0;
        boolean endOfInput = false;
        CoderResult result = CoderResult.UNDERFLOW;
        while (steps++ < 100_000) {
            int inLength = Math.min(inputLength - position, 1 + pieces.nextInt(64));
            if (!decode
                    && !CodingErrorAction.REPORT.equals(action)
                    && inLength < inputLength - position
                    && Character.isHighSurrogate(charsIn[position + inLength - 1])) {
                inLength++;
            }
            if (endOfInput || position + inLength == inputLength) {
                inLength = inputLength - position;
                endOfInput = true;
            }
            int inOffset = pieces.nextInt(16);
            int outOffset = pieces.nextInt(16);
            int consumed;
            if (decode) {
                byte[] in = new byte[inOffset + inLength];
                System.arraycopy(bytesIn, position, in, inOffset, inLength);
                char[] out = new char[outOffset + outLength];
                ByteBuffer inBuffer = ByteBuffer.wrap(in, inOffset, inLength);
                CharBuffer outBuffer = CharBuffer.wrap(out, outOffset, outLength);
                result = decoder.decode(inBuffer, outBuffer, endOfInput);
                consumed = inBuffer.position() - inOffset;
                transcript.append(new String(out, outOffset, outBuffer.position() - outOffset));
            } else {
                char[] in = new char[inOffset + inLength];
                System.arraycopy(charsIn, position, in, inOffset, inLength);
                byte[] out = new byte[outOffset + outLength];
                CharBuffer inBuffer = CharBuffer.wrap(in, inOffset, inLength);
                ByteBuffer outBuffer = ByteBuffer.wrap(out, outOffset, outLength);
                result = encoder.encode(inBuffer, outBuffer, endOfInput);
                consumed = inBuffer.position() - inOffset;
                transcript.append(
                        Arrays.toString(Arrays.copyOfRange(out, outOffset, outBuffer.position())));
            }
            assertFalse(cs + " unexpected overflow", result.isOverflow());
            transcript.append('|').append(result).append('|').append(consumed).append('\n');
            position += consumed;
            if (result.isError()) {
                position = Math.min(position + result.length(), inputLength);
            }
            if (position >= inputLength && result.isUnderflow()) {
                break;
            }
        }
        assertTrue(
                cs + " did not finish transcoding within step limit",
                position >= inputLength && result.isUnderflow());

        int flushOffset = pieces.nextInt(16);
        CoderResult flushResult;
        if (decode) {
            char[] flushOut = new char[flushOffset + outLength];
            CharBuffer flushBuf = CharBuffer.wrap(flushOut, flushOffset, outLength);
            flushResult = decoder.flush(flushBuf);
            transcript
                    .append("FLUSH:")
                    .append(new String(flushOut, flushOffset, flushBuf.position() - flushOffset))
                    .append('|')
                    .append(flushResult)
                    .append('\n');
        } else {
            byte[] flushOut = new byte[flushOffset + outLength];
            ByteBuffer flushBuf = ByteBuffer.wrap(flushOut, flushOffset, outLength);
            flushResult = encoder.flush(flushBuf);
            transcript
                    .append("FLUSH:")
                    .append(
                            Arrays.toString(
                                    Arrays.copyOfRange(flushOut, flushOffset, flushBuf.position())))
                    .append('|')
                    .append(flushResult)
                    .append('\n');
        }
        assertFalse(cs + " unexpected flush overflow", flushResult.isOverflow());
        return transcript.toString();
    }
}
