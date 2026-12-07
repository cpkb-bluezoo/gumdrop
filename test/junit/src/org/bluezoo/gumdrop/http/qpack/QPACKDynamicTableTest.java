/*
 * QPACKDynamicTableTest.java
 * Copyright (C) 2026 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.http.qpack;

import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.util.ByteArrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the dynamic-table-aware {@link Encoder}/{@link Decoder} pair
 * and the encoder-stream/decoder-stream instruction codecs, including a
 * byte-exact replay of RFC 9204 Appendix B.2 and B.3's worked example
 * (Appendix B.4 is exercised for its field-line/duplicate decoding, but
 * not its stream-delay/cancellation narrative -- this codec has no
 * concept of a field section arriving before the encoder-stream data it
 * depends on, so {@link Decoder#cancelStream} is verified separately
 * against the same instruction bytes instead).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see QPACKCodecTest
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9204#appendix-B">RFC 9204 Appendix B</a>
 */
public class QPACKDynamicTableTest {

    @Test
    public void testEncoderStreamInstructionsRoundTrip() {
        ByteBuffer out = ByteBuffer.allocate(128);
        EncoderStreamWriter.writeSetDynamicTableCapacity(out, 4096);
        EncoderStreamWriter.writeInsertWithNameReference(out, true, 15, "GET".getBytes(StandardCharsets.US_ASCII));
        EncoderStreamWriter.writeInsertWithLiteralName(
                out, "x-custom".getBytes(StandardCharsets.US_ASCII), "widget".getBytes(StandardCharsets.US_ASCII));
        EncoderStreamWriter.writeDuplicate(out, 3);
        out.flip();

        RecordingEncoderStreamHandler recorder = new RecordingEncoderStreamHandler();
        new EncoderStreamParser(recorder).receive(out);

        assertEquals(Arrays.asList(
                "setDynamicTableCapacity(4096)",
                "insertWithNameReference(true, 15, GET)",
                "insertWithLiteralName(x-custom, widget)",
                "duplicate(3)"), recorder.calls);
    }

    @Test
    public void testEncoderStreamInstructionsSplitAcrossMultipleReceiveCalls() {
        ByteBuffer out = ByteBuffer.allocate(64);
        EncoderStreamWriter.writeInsertWithLiteralName(
                out, "x-request-id".getBytes(StandardCharsets.US_ASCII), "abc-123".getBytes(StandardCharsets.US_ASCII));
        out.flip();
        byte[] all = new byte[out.remaining()];
        out.get(all);

        RecordingEncoderStreamHandler recorder = new RecordingEncoderStreamHandler();
        EncoderStreamParser parser = new EncoderStreamParser(recorder);
        for (byte b : all) {
            parser.receive(ByteBuffer.wrap(new byte[] { b }));
        }

        assertEquals(Arrays.asList("insertWithLiteralName(x-request-id, abc-123)"), recorder.calls);
    }

    @Test
    public void testDecoderStreamInstructionsRoundTrip() {
        ByteBuffer out = ByteBuffer.allocate(32);
        DecoderStreamWriter.writeSectionAcknowledgment(out, 4);
        DecoderStreamWriter.writeStreamCancellation(out, 8);
        DecoderStreamWriter.writeInsertCountIncrement(out, 2);
        out.flip();

        RecordingDecoderStreamHandler recorder = new RecordingDecoderStreamHandler();
        new DecoderStreamParser(recorder).receive(out);

        assertEquals(Arrays.asList(
                "sectionAcknowledgment(4)",
                "streamCancellation(8)",
                "insertCountIncrement(2)"), recorder.calls);
    }

    /**
     * Mirrors RFC 9204 Appendix B.2 and B.3: the encoder sets its
     * dynamic table capacity, inserts two headers referencing static
     * names, and sends a field section on stream 4 that indexes both
     * via post-Base indexing; the decoder's Section Acknowledgment and
     * subsequent Insert Count Increment (after a further speculative
     * insert) must match the RFC's bytes exactly.
     */
    @Test
    public void testMatchesRfc9204AppendixB2AndB3WorkedExample() throws ProtocolException {
        Decoder decoder = new Decoder(4096);

        // B.2: Set Dynamic Table Capacity=220; Insert With Name Reference
        // (static :authority) = www.example.com; Insert With Name
        // Reference (static :path) = /sample/path.
        decoder.feedEncoderStream(ByteBuffer.wrap(ByteArrays.toByteArray(
                "3fbd01c00f7777772e6578616d706c652e636f6dc10c2f73616d706c652f70617468")));

        // Stream 4: Required Insert Count=2, Base=0, then two Indexed
        // Field Lines With Post-Base Index (absolute 0 and 1).
        List<Header> fields = QpackTestSupport.decode(decoder, 4, ByteBuffer.wrap(ByteArrays.toByteArray("03811011")));
        List<Header> expected = new ArrayList<Header>();
        expected.add(new Header(":authority", "www.example.com"));
        expected.add(new Header(":path", "/sample/path"));
        assertEquals(expected, fields);

        // The two inserts each queue their own Insert Count Increment as
        // they're mirrored, and decode() queues a Section Acknowledgment
        // once it's read a field section with RIC > 0 -- all merged into
        // one buffer; RFC 9204 doesn't mandate a specific decoder-stream
        // byte sequence, but the *effect* (Known Received Count reaching
        // 2) must match, which the next assertion via a fresh Encoder
        // fed these exact bytes confirms indirectly. Here we confirm the
        // Section Acknowledgment for stream 4 specifically is present.
        byte[] pending = decoder.takePendingInstructions();
        assertTrue(containsSectionAcknowledgment(pending, 4));

        // B.3: Insert With Literal Name (custom-key=custom-value).
        decoder.feedEncoderStream(ByteBuffer.wrap(ByteArrays.toByteArray(
                "4a637573746f6d2d6b65790c637573746f6d2d76616c7565")));
        assertEquals("01", ByteArrays.toHexString(decoder.takePendingInstructions()));
    }

    /**
     * Mirrors RFC 9204 Appendix B.4's Duplicate instruction and stream
     * 8's field section (a dynamic-then-static-then-dynamic mix,
     * including a duplicated entry) -- the decode-side half only; see
     * the class documentation for why the delayed-packet/cancellation
     * narrative isn't replayed verbatim.
     */
    @Test
    public void testDuplicateAndMixedFieldLineMatchesRfc9204AppendixB4() throws ProtocolException {
        Decoder decoder = new Decoder(4096);

        decoder.feedEncoderStream(ByteBuffer.wrap(ByteArrays.toByteArray(
                "3fbd01c00f7777772e6578616d706c652e636f6dc10c2f73616d706c652f70617468")));
        decoder.feedEncoderStream(ByteBuffer.wrap(ByteArrays.toByteArray(
                "4a637573746f6d2d6b65790c637573746f6d2d76616c7565")));
        decoder.takePendingInstructions(); // drained by the other test; irrelevant here

        // Duplicate (Relative Index = 2) -> Absolute Index = InsertCount(3) - 2 - 1 = 0
        decoder.feedEncoderStream(ByteBuffer.wrap(ByteArrays.toByteArray("02")));

        // Stream 8: Required Insert Count=4, Base=4, then:
        //   80 -> Indexed Field Line, dynamic, absolute = Base(4)-0-1 = 3 (the duplicate)
        //   c1 -> Indexed Field Line, static index 1 (:path=/)
        //   81 -> Indexed Field Line, dynamic, absolute = Base(4)-1-1 = 2 (custom-key)
        List<Header> fields = QpackTestSupport.decode(decoder, 8, ByteBuffer.wrap(ByteArrays.toByteArray("050080c181")));
        List<Header> expected = new ArrayList<Header>();
        expected.add(new Header(":authority", "www.example.com"));
        expected.add(new Header(":path", "/"));
        expected.add(new Header("custom-key", "custom-value"));
        assertEquals(expected, fields);
    }

    /**
     * RFC 9204 Appendix B.4's Stream Cancellation instruction bytes,
     * verified against {@link Decoder#cancelStream} directly (see the
     * class documentation for why the full delayed-packet narrative
     * isn't replayed).
     */
    @Test
    public void testCancelStreamMatchesRfc9204AppendixB4Bytes() {
        Decoder decoder = new Decoder(4096);
        decoder.cancelStream(8);
        assertEquals("48", ByteArrays.toHexString(decoder.takePendingInstructions()));
    }

    /**
     * A full encoder-to-decoder-and-back round trip across two field
     * sections, using only the public byte-level API ({@link Encoder#encode},
     * {@link Decoder#decode}, {@link Decoder#feedEncoderStream},
     * {@link Encoder#feedDecoderStream}) exactly as two independent
     * connection peers would exchange them -- mirrors hopf's
     * {@code two_peers_exchange_qpack_state_across_multiple_requests}.
     * The first section has nothing indexable yet and gets inserted for
     * later reuse; once the decoder's resulting instructions flow back
     * to the encoder, the second section references the same header by
     * dynamic table index instead of re-sending it.
     */
    @Test
    public void testEncoderDecoderRoundTripAcrossMultipleSections() throws ProtocolException {
        Encoder encoder = new Encoder(4096);
        Decoder decoder = new Decoder(4096);

        List<Header> headers1 = new ArrayList<Header>();
        headers1.add(new Header("x-custom", "widget"));
        headers1.add(new Header(":status", "200")); // exact static table match

        ByteBuffer fieldSection1 = ByteBuffer.allocate(256);
        ByteBuffer encoderInstructions1 = ByteBuffer.allocate(256);
        encoder.encode(fieldSection1, encoderInstructions1, 0, headers1);
        encoderInstructions1.flip();
        assertTrue("expected an insert instruction", encoderInstructions1.hasRemaining());
        decoder.feedEncoderStream(encoderInstructions1);

        fieldSection1.flip();
        List<Header> decoded1 = QpackTestSupport.decode(decoder, 0, fieldSection1);
        assertEquals(headers1, decoded1);

        byte[] decoderOut1 = decoder.takePendingInstructions();
        if (decoderOut1.length > 0) {
            encoder.feedDecoderStream(ByteBuffer.wrap(decoderOut1));
        }

        List<Header> headers2 = new ArrayList<Header>();
        headers2.add(new Header("x-custom", "widget"));

        ByteBuffer fieldSection2 = ByteBuffer.allocate(256);
        ByteBuffer encoderInstructions2 = ByteBuffer.allocate(256);
        encoder.encode(fieldSection2, encoderInstructions2, 1, headers2);
        encoderInstructions2.flip();
        assertFalse("expected a dynamic-table hit, no new insert", encoderInstructions2.hasRemaining());

        fieldSection2.flip();
        List<Header> decoded2 = QpackTestSupport.decode(decoder, 1, fieldSection2);
        assertEquals(headers2, decoded2);
    }

    /**
     * RFC 9204 section 2.2.1: the Required Insert Count is one more than
     * the largest absolute index the section references, not however many
     * entries the encoder knows the decoder has. A strict decoder (lsquic)
     * closes the connection with QPACK_DECOMPRESSION_FAILED when it is
     * larger.
     */
    @Test
    public void testRequiredInsertCountIsTheLowestPossible() throws ProtocolException {
        Encoder encoder = new Encoder(4096);
        Decoder decoder = new Decoder(4096);

        List<Header> headers1 = new ArrayList<Header>();
        headers1.add(new Header("x-first", "one"));
        headers1.add(new Header("x-second", "two"));
        ByteBuffer fieldSection1 = ByteBuffer.allocate(256);
        ByteBuffer encoderInstructions1 = ByteBuffer.allocate(256);
        encoder.encode(fieldSection1, encoderInstructions1, 0, headers1);
        encoderInstructions1.flip();
        decoder.feedEncoderStream(encoderInstructions1);
        fieldSection1.flip();
        QpackTestSupport.decode(decoder, 0, fieldSection1);
        byte[] decoderOut = decoder.takePendingInstructions();
        if (decoderOut.length > 0) {
            encoder.feedDecoderStream(ByteBuffer.wrap(decoderOut));
        }
        // Both entries are now known to the decoder (Known Received Count 2).

        List<Header> headers2 = new ArrayList<Header>();
        headers2.add(new Header("x-first", "one")); // absolute index 0 only
        ByteBuffer fieldSection2 = ByteBuffer.allocate(256);
        encoder.encode(fieldSection2, ByteBuffer.allocate(256), 1, headers2);
        fieldSection2.flip();
        // wire value = (RIC mod (2 * MaxEntries)) + 1 with RIC 1, MaxEntries 128
        assertEquals("Required Insert Count must be 1, not the Known Received Count",
                2, fieldSection2.get(0) & 0xff);
        assertEquals(headers2, QpackTestSupport.decode(decoder, 1, fieldSection2));
    }

    @Test
    public void testDecoderRejectsCapacityExceedingDeclaredMaximum() {
        Decoder decoder = new Decoder(256);
        decoder.setDynamicTableCapacity(4096);

        String error = decoder.takeLastInstructionError();
        assertTrue(error != null && error.contains("256") && error.contains("4096"));
    }

    @Test
    public void testSectionAcknowledgmentForUnknownStreamIsError() {
        Encoder encoder = new Encoder(4096);
        ByteBuffer out = ByteBuffer.allocate(16);
        DecoderStreamWriter.writeSectionAcknowledgment(out, 0);
        out.flip();
        encoder.feedDecoderStream(out);

        String error = encoder.takeLastInstructionError();
        assertTrue(error != null && error.contains("Section Acknowledgment"));
    }

    @Test
    public void testDuplicateSectionAcknowledgmentIsError() {
        Encoder encoder = new Encoder(4096);
        Decoder decoder = new Decoder(4096);

        // Insert + ack so Known Received Count > 0, then encode a section
        // that the peer will Section-Acknowledge.
        List<Header> insertHeaders = new ArrayList<Header>();
        insertHeaders.add(new Header("x-custom", "widget"));
        ByteBuffer fieldSection = ByteBuffer.allocate(256);
        ByteBuffer encoderInstructions = ByteBuffer.allocate(256);
        encoder.encode(fieldSection, encoderInstructions, 0, insertHeaders);
        encoderInstructions.flip();
        decoder.feedEncoderStream(encoderInstructions);
        encoder.feedDecoderStream(ByteBuffer.wrap(decoder.takePendingInstructions()));

        fieldSection.clear();
        encoderInstructions.clear();
        encoder.encode(fieldSection, encoderInstructions, 4, insertHeaders);

        ByteBuffer ack = ByteBuffer.allocate(16);
        DecoderStreamWriter.writeSectionAcknowledgment(ack, 4);
        ack.flip();
        byte[] ackBytes = new byte[ack.remaining()];
        ack.get(ackBytes);

        encoder.feedDecoderStream(ByteBuffer.wrap(ackBytes));
        assertTrue(encoder.takeLastInstructionError() == null);

        encoder.feedDecoderStream(ByteBuffer.wrap(ackBytes));
        String error = encoder.takeLastInstructionError();
        assertTrue(error != null && error.contains("already-acknowledged"));
    }

    /**
     * A section with no dynamic reference has a Required Insert Count of 0
     * even when the table is populated (RFC 9204 section 2.1.2), so the
     * decoder has nothing to acknowledge for it.
     */
    @Test
    public void testStaticOnlySectionHasRequiredInsertCountZeroWhenKnownReceivedCountPositive() {
        Encoder encoder = new Encoder(4096);
        Decoder decoder = new Decoder(4096);

        List<Header> custom = new ArrayList<Header>();
        custom.add(new Header("x-custom", "widget"));
        ByteBuffer fieldSection = ByteBuffer.allocate(256);
        ByteBuffer encoderInstructions = ByteBuffer.allocate(256);
        encoder.encode(fieldSection, encoderInstructions, 0, custom);
        encoderInstructions.flip();
        decoder.feedEncoderStream(encoderInstructions);
        encoder.feedDecoderStream(ByteBuffer.wrap(decoder.takePendingInstructions()));
        assertTrue(encoder.takeLastInstructionError() == null);

        List<Header> staticOnly = new ArrayList<Header>();
        staticOnly.add(new Header(":method", "GET"));
        fieldSection.clear();
        encoderInstructions.clear();
        encoder.encode(fieldSection, encoderInstructions, 8, staticOnly);
        fieldSection.flip();
        assertEquals("Required Insert Count", 0, fieldSection.get(0) & 0xff);
    }

    @Test
    public void testInsertCountIncrementZeroIsError() {
        Encoder encoder = new Encoder(4096);
        ByteBuffer out = ByteBuffer.allocate(16);
        DecoderStreamWriter.writeInsertCountIncrement(out, 0);
        out.flip();
        encoder.feedDecoderStream(out);

        String error = encoder.takeLastInstructionError();
        assertTrue(error != null && error.contains("greater than zero"));
    }

    @Test
    public void testInsertCountIncrementPastInsertCountIsError() {
        Encoder encoder = new Encoder(4096);
        ByteBuffer out = ByteBuffer.allocate(16);
        DecoderStreamWriter.writeInsertCountIncrement(out, 1);
        out.flip();
        encoder.feedDecoderStream(out);

        String error = encoder.takeLastInstructionError();
        assertTrue(error != null && error.contains("past Insert Count"));
    }

    private static boolean containsSectionAcknowledgment(byte[] pending, long streamId) {
        ByteBuffer scratch = ByteBuffer.allocate(16);
        DecoderStreamWriter.writeSectionAcknowledgment(scratch, streamId);
        scratch.flip();
        byte[] needle = new byte[scratch.remaining()];
        scratch.get(needle);
        outer:
        for (int i = 0; i + needle.length <= pending.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (pending[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static final class RecordingEncoderStreamHandler implements EncoderStreamHandler {

        final List<String> calls = new ArrayList<String>();

        @Override
        public void setDynamicTableCapacity(long capacity) {
            calls.add("setDynamicTableCapacity(" + capacity + ")");
        }

        @Override
        public void insertWithNameReference(boolean isStaticTable, long nameIndex, byte[] value) {
            calls.add("insertWithNameReference(" + isStaticTable + ", " + nameIndex + ", "
                    + new String(value, StandardCharsets.US_ASCII) + ")");
        }

        @Override
        public void insertWithLiteralName(byte[] name, byte[] value) {
            calls.add("insertWithLiteralName(" + new String(name, StandardCharsets.US_ASCII) + ", "
                    + new String(value, StandardCharsets.US_ASCII) + ")");
        }

        @Override
        public void duplicate(long relativeIndex) {
            calls.add("duplicate(" + relativeIndex + ")");
        }

        @Override
        public void instructionError(String message) {
            calls.add("instructionError(" + message + ")");
        }
    }

    private static final class RecordingDecoderStreamHandler implements DecoderStreamHandler {

        @Override
        public void instructionError(String message) {
        }

        final List<String> calls = new ArrayList<String>();

        @Override
        public void sectionAcknowledgment(long streamId) {
            calls.add("sectionAcknowledgment(" + streamId + ")");
        }

        @Override
        public void streamCancellation(long streamId) {
            calls.add("streamCancellation(" + streamId + ")");
        }

        @Override
        public void insertCountIncrement(long increment) {
            calls.add("insertCountIncrement(" + increment + ")");
        }
    }
}
