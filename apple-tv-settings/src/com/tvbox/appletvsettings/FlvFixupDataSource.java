package com.tvbox.appletvsettings;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;

/**
 * Wraps a DataSource and repairs FLV streams from phone screen-cast endpoints
 * (e.g. http://phone:8080/upnp.flv): their AAC audio tags are raw frames only with no
 * AAC Sequence Header, which makes media3's FlvExtractor throw a NullPointerException
 * (SampleQueue.commitSample -> checkNotNull(upstreamFormat)).
 *
 * <p>This wrapper parses the FLV tag stream and, before the first raw AAC frame, emits a
 * synthesized FLV audio tag carrying an AAC Sequence Header (AAC-LC, sample rate and
 * channel count derived from the FLV audio header byte). Everything else passes through
 * byte-for-byte.
 */
@UnstableApi
public final class FlvFixupDataSource implements DataSource {

    private final DataSource upstream;
    private byte[] out = new byte[0];
    private int outPos = 0;
    private boolean eof = false;
    private boolean passthrough = false;
    private boolean headerDone = false;
    private boolean sawSeqHeader = false;
    private boolean insertedSeq = false;

    public FlvFixupDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    @Override public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override public Uri getUri() {
        return upstream.getUri();
    }

    @Override public long open(DataSpec dataSpec) throws IOException {
        long r = upstream.open(dataSpec);
        // Only repair a stream requested from its start; range/seek requests pass through.
        passthrough = dataSpec.position != 0;
        android.util.Log.d("FlvFixup", "open pos=" + dataSpec.position + " len=" + dataSpec.length + " pass=" + passthrough);
        return r;
    }

    @Override public void close() throws IOException {
        upstream.close();
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (outPos >= out.length) {
            if (eof) return C.RESULT_END_OF_INPUT;
            if (!fillNext()) return C.RESULT_END_OF_INPUT;
        }
        int n = Math.min(length, out.length - outPos);
        System.arraycopy(out, outPos, buffer, offset, n);
        outPos += n;
        return n;
    }

    private static int readUpstream(DataSource ds, byte[] b, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = ds.read(b, off + total, len - total);
            if (r == C.RESULT_END_OF_INPUT || r < 0) break;
            total += r;
        }
        return total;
    }

    private boolean fillNext() throws IOException {
        outPos = 0;
        out = new byte[0];
        // diagnostic counters
        if (!headerDone) android.util.Log.d("FlvFixup", "header start pass=" + passthrough);
        if (passthrough) {
            byte[] tmp = new byte[64 * 1024];
            int r = upstream.read(tmp, 0, tmp.length);
            if (r == C.RESULT_END_OF_INPUT || r < 0) { eof = true; return false; }
            out = new byte[r];
            System.arraycopy(tmp, 0, out, 0, r);
            return true;
        }
        if (!headerDone) {
            byte[] h = new byte[13];
            int n = readUpstream(upstream, h, 0, 13);
            if (n <= 0) { eof = true; return false; }
            if (n < 13 || h[0] != 'F' || h[1] != 'L' || h[2] != 'V') {
                // Not an FLV stream: forward as-is.
                passthrough = true;
                out = new byte[n];
                System.arraycopy(h, 0, out, 0, n);
                if (n < 13) eof = true;
                return true;
            }
            headerDone = true;
            out = h;
            return true;
        }
        // Read one FLV tag: 11-byte header + dataSize + 4-byte previous tag size.
        byte[] th = new byte[11];
        int n = readUpstream(upstream, th, 0, 11);
        if (n <= 0) { eof = true; return false; }
        if (n < 11) {
            out = new byte[n];
            System.arraycopy(th, 0, out, 0, n);
            eof = true;
            return true;
        }
        int type = th[0] & 0xff;
        int dataSize = ((th[1] & 0xff) << 16) | ((th[2] & 0xff) << 8) | (th[3] & 0xff);
        if (dataSize < 0 || dataSize > 16 * 1024 * 1024) {
            // Sanity guard: give up on fixing, pass the rest through raw.
            passthrough = true;
            byte[] rest = new byte[11 + dataSize];
            System.arraycopy(th, 0, rest, 0, 11);
            out = rest;
            return true;
        }
        byte[] tag = new byte[11 + dataSize + 4];
        System.arraycopy(th, 0, tag, 0, 11);
        int got = readUpstream(upstream, tag, 11, dataSize + 4);
        if (got < dataSize + 4) {
            out = new byte[11 + got];
            System.arraycopy(tag, 0, out, 0, out.length);
            eof = true;
            return true;
        }
        if (type == 8 && dataSize >= 2) {
            int audioHeader = tag[11] & 0xff;
            int soundFormat = (audioHeader >> 4) & 0x0f;
            int aacPacketType = tag[12] & 0xff;
            if (soundFormat == 10) { // AAC
                if (aacPacketType == 0) {
                    sawSeqHeader = true;
                } else if (!sawSeqHeader && !insertedSeq) {
                    insertedSeq = true;
                    byte[] seqTag = buildAacSeqHeaderTag(th, audioHeader);
                    byte[] merged = new byte[seqTag.length + tag.length];
                    System.arraycopy(seqTag, 0, merged, 0, seqTag.length);
                    System.arraycopy(tag, 0, merged, seqTag.length, tag.length);
                    out = merged;
                    return true;
                }
            }
        }
        out = tag;
        return true;
    }

    /** Build an FLV AAC sequence-header audio tag matching the timestamp of the raw frame. */
    private static byte[] buildAacSeqHeaderTag(byte[] origTagHeader, int audioHeaderByte) {
        int rateIdx = (audioHeaderByte >> 2) & 0x03;
        boolean stereo = (audioHeaderByte & 0x01) != 0;
        // FLV AAC rates: 0=5.5k, 1=11k, 2=22k, 3=44k -> AAC samplingFrequencyIndex
        int[] aacFreqIndex = {11, 10, 7, 4};
        int freqIdx = aacFreqIndex[Math.max(0, Math.min(3, rateIdx))];
        int chanCfg = stereo ? 2 : 1;
        // AudioSpecificConfig: AAC-LC (audioObjectType=2), freq index, channel config.
        int asc = (2 << 11) | (freqIdx << 7) | (chanCfg << 3);
        byte[] data = new byte[]{
                (byte) audioHeaderByte, // keep format/rate/size/type bits (soundFormat=10)
                0x00,                   // AACPacketType = sequence header
                (byte) ((asc >> 8) & 0xff),
                (byte) (asc & 0xff)
        };
        int ds = data.length;
        byte[] tag = new byte[11 + ds + 4];
        tag[0] = 8;
        tag[1] = (byte) ((ds >> 16) & 0xff);
        tag[2] = (byte) ((ds >> 8) & 0xff);
        tag[3] = (byte) (ds & 0xff);
        System.arraycopy(origTagHeader, 4, tag, 4, 7); // same timestamp + stream id
        System.arraycopy(data, 0, tag, 11, ds);
        int prev = 11 + ds;
        tag[prev] = (byte) ((prev >> 24) & 0xff);
        tag[prev + 1] = (byte) ((prev >> 16) & 0xff);
        tag[prev + 2] = (byte) ((prev >> 8) & 0xff);
        tag[prev + 3] = (byte) (prev & 0xff);
        return tag;
    }
}
