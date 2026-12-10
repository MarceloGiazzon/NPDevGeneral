package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Rung 4 / S3.0 (G4): a frame length is checked against a cap before a single payload byte is read or allocated. */
class PluginIpcFrameCodecLimitTest {

    private static byte[] header(int length) {
        return new byte[] {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
    }

    private static byte[] encodedResponse(Object value) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PluginIpcFrameCodec.writeResponse(out, PluginIpcFrame.ResponseFrame.success("req-1", value));
        return out.toByteArray();
    }

    @Test
    void aHugeAnnouncedLengthIsRefusedBeforeAnyPayloadIsRead() {
        // Only the 4 header bytes exist. An implementation that tried to read the payload first would fail with a
        // truncated-frame EOFException instead -- so the exception TYPE proves the cap was checked first.
        ByteArrayInputStream onlyAHeader = new ByteArrayInputStream(header(2_000_000_000));

        PluginIpcFrameTooLargeException refused = assertThrows(PluginIpcFrameTooLargeException.class,
                () -> PluginIpcFrameCodec.readFrame(onlyAHeader));

        assertEquals(2_000_000_000L, refused.announcedBytes());
        assertTrue(refused.getMessage().startsWith(PluginIpcFrameTooLargeException.CODE), refused.getMessage());
        assertEquals(0, onlyAHeader.available(), "the 4 header bytes were consumed and nothing else existed");
    }

    @Test
    void positiveControlTheSameFrameIsReadWhenTheCapIsExactlyItsSize() throws Exception {
        byte[] wire = encodedResponse("hello");
        int payloadLength = new DataInputStream(new ByteArrayInputStream(wire)).readInt();

        PluginIpcFrame frame = PluginIpcFrameCodec.readFrame(new ByteArrayInputStream(wire), payloadLength);

        assertInstanceOf(PluginIpcFrame.ResponseFrame.class, frame);
        assertThrows(PluginIpcFrameTooLargeException.class,
                () -> PluginIpcFrameCodec.readFrame(new ByteArrayInputStream(wire), payloadLength - 1));
    }

    @Test
    void theDefaultCapIs16MiBAndAFrameJustUnderItStillRoundTrips() throws Exception {
        assertEquals(16 * 1024 * 1024, PluginIpcFrameCodec.MAX_FRAME_BYTES);
        byte[] wire = encodedResponse("x".repeat(1024 * 1024));

        assertInstanceOf(PluginIpcFrame.ResponseFrame.class, PluginIpcFrameCodec.readFrame(new ByteArrayInputStream(wire)));
    }

    @Test
    void aWriterRefusesToEmitAFrameOverTheCapAndWritesNothing() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        assertThrows(PluginIpcFrameTooLargeException.class, () -> PluginIpcFrameCodec.writeResponse(out,
                PluginIpcFrame.ResponseFrame.success("req-1", "x".repeat(PluginIpcFrameCodec.MAX_FRAME_BYTES + 1))));

        assertEquals(0, out.size(), "nothing may reach the pipe, or the peer would read a truncated frame");
    }

    @Test
    void aNegativeLengthAndATruncatedFrameStillFailAsBefore() {
        assertThrows(IOException.class, () -> PluginIpcFrameCodec.readFrame(new ByteArrayInputStream(header(-5))));
        byte[] truncated = new byte[8];
        System.arraycopy(header(100), 0, truncated, 0, 4);
        assertThrows(EOFException.class, () -> PluginIpcFrameCodec.readFrame(new ByteArrayInputStream(truncated)));
    }
}
