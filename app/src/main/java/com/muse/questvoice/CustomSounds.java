package com.muse.questvoice;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Custom soundboard sounds (v0.4.0).
 *
 * Import flow: SAF picker (audio/*) -> copy the picked file into cache
 * -> decode with MediaExtractor + MediaCodec (mp3/wav/ogg/m4a/flac,
 * whatever the device codecs support) -> downmix to mono -> linear
 * resample to 48 kHz -> trim to {@link #MAX_SECONDS} -> peak-normalize
 * -> store as raw 16-bit LE PCM in internal storage
 * (filesDir/custom_sounds/<id>.pcm) with a sounds.json metadata file.
 *
 * Storing decoded 48 kHz PCM (instead of the original compressed file)
 * means playback never touches a codec: bridge mode (48 kHz) uses the
 * samples as-is, local mode (16 kHz) linear-resamples on first play and
 * caches the result. 30 s mono 48 kHz PCM16 is ~2.9 MB per sound —
 * fine for a soundboard, and the cap keeps a stray full song from
 * eating storage or RAM (float[] playback buffer is ~5.8 MB worst case).
 */
public final class CustomSounds {

    public static final int STORE_RATE = 48000;
    public static final int MAX_SECONDS = 30;
    private static final long MAX_IMPORT_BYTES = 64L * 1024 * 1024;
    private static final float TARGET_PEAK = 0.89f;
    private static final float MAX_BOOST = 4.0f;   // +12 dB, don't amplify hiss forever

    public static final class Sound {
        public final String id;
        public String name;
        public final long durationMs;
        final File file;
        private float[] pcm48;                 // lazy cache
        private float[] resampled;             // cache for one other rate
        private int resampledRate;

        Sound(String id, String name, long durationMs, File file) {
            this.id = id;
            this.name = name;
            this.durationMs = durationMs;
            this.file = file;
        }

        /** Mono float samples at the requested rate (48k native). */
        public synchronized float[] samplesAt(int rate) throws Exception {
            if (pcm48 == null) pcm48 = readPcm16(file);
            if (rate == STORE_RATE) return pcm48;
            if (resampled == null || resampledRate != rate) {
                resampled = resample(pcm48, STORE_RATE, rate);
                resampledRate = rate;
            }
            return resampled;
        }
    }

    public static final class ImportResult {
        public final Sound sound;
        public final boolean trimmed;
        public final String sourceDesc;        // e.g. "mp3, 44.1 kHz stereo"
        ImportResult(Sound s, boolean t, String d) {
            sound = s; trimmed = t; sourceDesc = d;
        }
    }

    private final File dir;
    private final File metaFile;
    private final List<Sound> sounds = new ArrayList<Sound>();

    public CustomSounds(Context ctx) {
        dir = new File(ctx.getFilesDir(), "custom_sounds");
        if (!dir.exists()) dir.mkdirs();
        metaFile = new File(dir, "sounds.json");
        loadMeta();
    }

    public synchronized List<Sound> list() {
        return new ArrayList<Sound>(sounds);
    }

    // ------------------------------------------------------------ import

    /**
     * Decode + store the picked audio file. Call off the UI thread.
     * Throws Exception with a user-readable message on failure.
     */
    public ImportResult importSound(Context ctx, Uri uri) throws Exception {
        String displayName = queryDisplayName(ctx, uri);
        File tmp = new File(ctx.getCacheDir(),
                "qvb-import-" + System.currentTimeMillis());
        try {
            copyToFile(ctx, uri, tmp);
            Decoded dec = decode(tmp);
            if (dec.samples.length < STORE_RATE / 20) {
                throw new Exception("That file decoded to (almost) no audio.");
            }
            float[] pcm = resample(dec.samples, dec.sampleRate, STORE_RATE);
            boolean trimmed = false;
            int maxSamples = MAX_SECONDS * STORE_RATE;
            if (pcm.length > maxSamples) {
                float[] cut = new float[maxSamples];
                System.arraycopy(pcm, 0, cut, 0, maxSamples);
                // 5 ms fade so the trim doesn't click.
                int fade = STORE_RATE / 200;
                for (int i = 0; i < fade; i++) {
                    cut[maxSamples - 1 - i] *= (float) i / fade;
                }
                pcm = cut;
                trimmed = true;
            }
            normalize(pcm);

            String id = "s" + System.currentTimeMillis();
            File out = new File(dir, id + ".pcm");
            writePcm16(out, pcm);
            String name = cleanName(displayName);
            long durationMs = pcm.length * 1000L / STORE_RATE;
            Sound sound = new Sound(id, name, durationMs, out);
            synchronized (this) {
                sounds.add(sound);
                saveMeta();
            }
            return new ImportResult(sound, trimmed, dec.desc);
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    public synchronized void delete(Sound s) {
        sounds.remove(s);
        if (s.file.exists()) s.file.delete();
        saveMeta();
    }

    public synchronized void rename(Sound s, String newName) {
        s.name = cleanName(newName);
        saveMeta();
    }

    // -------------------------------------------------------------- meta

    private void loadMeta() {
        sounds.clear();
        if (!metaFile.exists()) return;
        try {
            JSONArray arr = new JSONArray(readText(metaFile));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.getString("id");
                File f = new File(dir, id + ".pcm");
                if (!f.exists()) continue;    // orphaned metadata; skip
                sounds.add(new Sound(id, o.optString("name", "Sound"),
                        o.optLong("durationMs", 0), f));
            }
        } catch (Exception ignored) {
            // Corrupt metadata: start empty rather than crash. PCM files
            // remain on disk but unlisted; acceptable for a soundboard.
        }
    }

    private void saveMeta() {
        try {
            JSONArray arr = new JSONArray();
            for (Sound s : sounds) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("durationMs", s.durationMs);
                arr.put(o);
            }
            FileOutputStream fos = new FileOutputStream(metaFile);
            try {
                fos.write(arr.toString().getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ decode

    private static final class Decoded {
        float[] samples;         // mono, at sampleRate
        int sampleRate;
        String desc;
    }

    private Decoded decode(File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = f;
                    break;
                }
            }
            if (track < 0) throw new Exception("No audio track in that file.");
            extractor.selectTrack(track);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int srcChannels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            // Bound decode work: a bit past the cap, then stop. (Trim
            // happens after resampling; this just avoids decoding a
            // 3-hour podcast to find out.)
            int maxSrcSamples = (MAX_SECONDS + 2) * srcRate;
            FloatBuf out = new FloatBuf(Math.min(maxSrcSamples, srcRate * 10));
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int channels = srcChannels;
            int pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT;
            long deadline = System.currentTimeMillis() + 60000;

            while (!outputDone) {
                if (System.currentTimeMillis() > deadline) {
                    throw new Exception("Decoding timed out.");
                }
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        int size = extractor.readSampleData(in, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size,
                                    extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer buf = codec.getOutputBuffer(outIdx);
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        buf.order(ByteOrder.nativeOrder());
                        appendMono(out, buf, channels, pcmEncoding);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                    if (out.size() >= maxSrcSamples) outputDone = true;
                }
            }

            Decoded d = new Decoded();
            d.samples = out.toArray();
            d.sampleRate = srcRate;
            d.desc = mime.replace("audio/", "") + ", "
                    + String.format(Locale.US, "%.1f kHz", srcRate / 1000f)
                    + (srcChannels >= 2 ? " stereo" : " mono");
            return d;
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().startsWith("No audio")) throw e;
            if (e.getMessage() != null && e.getMessage().startsWith("Decoding")) throw e;
            throw new Exception("Couldn't decode that file ("
                    + e.getClass().getSimpleName() + "). "
                    + "mp3/wav/ogg/m4a usually work.");
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                codec.release();
            }
            extractor.release();
        }
    }

    private void appendMono(FloatBuf out, ByteBuffer buf, int channels,
                            int pcmEncoding) {
        if (channels < 1) channels = 1;
        if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            int frames = buf.remaining() / (4 * channels);
            for (int i = 0; i < frames; i++) {
                float sum = 0f;
                for (int c = 0; c < channels; c++) sum += buf.getFloat();
                out.add(sum / channels);
            }
        } else {  // PCM16 (codec default)
            int frames = buf.remaining() / (2 * channels);
            for (int i = 0; i < frames; i++) {
                float sum = 0f;
                for (int c = 0; c < channels; c++) sum += buf.getShort() / 32768f;
                out.add(sum / channels);
            }
        }
    }

    /** Growable float array without boxing. */
    private static final class FloatBuf {
        private float[] data;
        private int size;
        FloatBuf(int cap) { data = new float[Math.max(1024, cap)]; }
        void add(float v) {
            if (size == data.length) {
                float[] bigger = new float[data.length * 2];
                System.arraycopy(data, 0, bigger, 0, size);
                data = bigger;
            }
            data[size++] = v;
        }
        int size() { return size; }
        float[] toArray() {
            float[] r = new float[size];
            System.arraycopy(data, 0, r, 0, size);
            return r;
        }
    }

    // -------------------------------------------------------------- misc

    /** Linear-interpolation resample; plenty for a soundboard. */
    static float[] resample(float[] in, int fromRate, int toRate) {
        if (fromRate == toRate) return in;
        int outLen = (int) ((long) in.length * toRate / fromRate);
        float[] out = new float[outLen];
        double step = (double) fromRate / toRate;
        for (int i = 0; i < outLen; i++) {
            double pos = i * step;
            int i0 = (int) pos;
            double frac = pos - i0;
            float a = in[Math.min(i0, in.length - 1)];
            float b = in[Math.min(i0 + 1, in.length - 1)];
            out[i] = (float) (a + (b - a) * frac);
        }
        return out;
    }

    private void normalize(float[] pcm) {
        float peak = 0f;
        for (float v : pcm) peak = Math.max(peak, Math.abs(v));
        if (peak < 0.001f) return;             // silence; leave it
        float gain = TARGET_PEAK / peak;
        if (gain > MAX_BOOST) gain = MAX_BOOST;
        if (gain > 0.99f && gain < 1.01f) return;
        for (int i = 0; i < pcm.length; i++) pcm[i] *= gain;
    }

    private void writePcm16(File f, float[] pcm) throws Exception {
        BufferedOutputStream out =
                new BufferedOutputStream(new FileOutputStream(f));
        try {
            byte[] chunk = new byte[8192];
            int ci = 0;
            for (float v : pcm) {
                int s = Math.round(Math.max(-1f, Math.min(1f, v)) * 32767f);
                chunk[ci++] = (byte) (s & 0xFF);
                chunk[ci++] = (byte) ((s >> 8) & 0xFF);
                if (ci == chunk.length) {
                    out.write(chunk);
                    ci = 0;
                }
            }
            if (ci > 0) out.write(chunk, 0, ci);
        } finally {
            out.close();
        }
    }

    private static float[] readPcm16(File f) throws Exception {
        int n = (int) (f.length() / 2);
        float[] pcm = new float[n];
        BufferedInputStream in =
                new BufferedInputStream(new FileInputStream(f));
        try {
            byte[] chunk = new byte[8192];
            int idx = 0;
            int carry = -1;
            int read;
            while ((read = in.read(chunk)) > 0) {
                int i = 0;
                if (carry >= 0 && read > 0) {
                    pcm[idx++] = (short) (carry | (chunk[0] << 8)) / 32768f;
                    carry = -1;
                    i = 1;
                }
                for (; i + 1 < read && idx < n; i += 2) {
                    pcm[idx++] = (short) ((chunk[i] & 0xFF)
                            | (chunk[i + 1] << 8)) / 32768f;
                }
                if (i < read) carry = chunk[i] & 0xFF;
            }
        } finally {
            in.close();
        }
        return pcm;
    }

    private void copyToFile(Context ctx, Uri uri, File dst) throws Exception {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("Couldn't open that file.");
        BufferedOutputStream out =
                new BufferedOutputStream(new FileOutputStream(dst));
        try {
            byte[] buf = new byte[65536];
            long total = 0;
            int read;
            BufferedInputStream bin = new BufferedInputStream(in);
            while ((read = bin.read(buf)) > 0) {
                total += read;
                if (total > MAX_IMPORT_BYTES) {
                    throw new Exception("File too big (over 64 MB).");
                }
                out.write(buf, 0, read);
            }
        } finally {
            out.close();
            in.close();
        }
    }

    private String queryDisplayName(Context ctx, Uri uri) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return "Custom sound";
    }

    private String cleanName(String raw) {
        String name = raw == null ? "Custom sound" : raw.trim();
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.replace('_', ' ').trim();
        if (name.isEmpty()) name = "Custom sound";
        if (name.length() > 40) name = name.substring(0, 40).trim();
        return name;
    }

    private String readText(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) > 0) bos.write(buf, 0, read);
        } finally {
            in.close();
        }
        return bos.toString("UTF-8");
    }
}
