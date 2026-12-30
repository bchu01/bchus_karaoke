package com.openoke.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;
import org.json.JSONObject;

/**
 * Listens to the Popsical mics during a song and scores the performance.
 * Records the same input Popsical's own scorer uses (MIC, 44.1 kHz stereo). Only the mics
 * are on this input, not the music. Audio is analysed live and never saved.
 *
 * Without the song's original melody we can't check you sang the *right* notes, so the score
 * rewards what we can measure:
 *   - Singing   (50%): how much of the song you were singing
 *   - In tune   (35%): how close your notes were to real musical notes (cents off a semitone)
 *   - Steady    (15%): how well you held notes instead of wobbling
 */
public class ScoreRecorder {
    private static final String TAG = "OpenOkeScore";
    private static final int RATE = 44100, BLOCK = 2048;   // ~46 ms per block

    private volatile boolean running, paused;
    private Thread thread;
    // stats (written by the recorder thread)
    private int total, voiced, pitched, held;
    private double sumCents, peak, floor = 1;
    private int lastMidi = -1;
    private volatile String liveNote = "";
    private volatile double liveMidi = -1;          // pitch being sung right now (MIDI, fractional), -1 = none
    private volatile long liveSeq;                  // counts analysed blocks, so the page can tell new readings
    // mic dropouts: the mic signal falling from clear singing to near silence within one block (~46 ms).
    // A voice fades over several blocks; an instant drop means the wireless link or the box cut the mic.
    private int dropouts, loudRun;
    private long lastDropout;
    private volatile double liveLevel;
    private volatile boolean micOk;
    private long startedAt;

    public synchronized void start() {
        stopThread();
        total = voiced = pitched = held = 0; dropouts = loudRun = 0; lastDropout = 0; liveMidi = -1; sumCents = peak = 0; floor = 1; lastMidi = -1;
        paused = false; micOk = false; liveNote = ""; liveLevel = 0;
        startedAt = System.currentTimeMillis();
        running = true;
        thread = new Thread(this::loop, "openoke-score");
        thread.start();
    }

    public void setPaused(boolean p) { paused = p; }

    // live readings for the pitch bars (read from their drawing thread)
    public long liveSeq() { return liveSeq; }
    public double liveMidi() { return liveMidi; }
    public boolean isRunning() { return running && !paused && micOk; }

    /** Stops listening and returns the result as JSON. */
    public synchronized String stop() {
        stopThread();
        return result().toString();
    }

    private void stopThread() {
        running = false;
        if (thread != null) { try { thread.join(1500); } catch (InterruptedException ignored) {} thread = null; }
    }

    /** Live level 0..1 and the note being sung, for an on-screen meter. */
    public String live() {
        try { return new JSONObject().put("level", liveLevel).put("note", liveNote).put("midi", Math.round(liveMidi * 100) / 100.0).put("seq", liveSeq).put("mic", micOk).put("on", running).toString(); }
        catch (Exception e) { return "{}"; }
    }

    private void loop() {
        AudioRecord rec = null;
        for (int attempt = 0; attempt < 5 && running && rec == null; attempt++) {
            try {
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, BLOCK * 8));
                if (r.getState() == AudioRecord.STATE_INITIALIZED) { r.startRecording(); rec = r; }
                else r.release();
            } catch (Exception e) { Log.w(TAG, "mic open failed", e); }
            if (rec == null) try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
        }
        if (rec == null) { Log.w(TAG, "no mic input available"); running = false; return; }
        micOk = true;
        short[] buf = new short[BLOCK * 2];
        float[] mono = new float[BLOCK];
        try {
            while (running) {
                int got = 0;
                while (got < buf.length && running) { int n = rec.read(buf, got, buf.length - got); if (n <= 0) break; got += n; }
                if (got < buf.length) continue;
                if (paused) { liveLevel = 0; liveMidi = -1; continue; }
                for (int i = 0; i < BLOCK; i++) mono[i] = (buf[2 * i] + buf[2 * i + 1]) / 65536f;
                analyse(mono);
            }
        } finally { try { rec.stop(); } catch (Exception ignored) {} rec.release(); }
    }

    private void analyse(float[] x) {
        double sum = 0;
        for (float v : x) sum += v * v;
        double rms = Math.sqrt(sum / x.length);
        total++;
        floor = Math.min(floor * 1.002, Math.max(rms, 1e-5));       // slowly adapting noise floor
        if (rms > peak) peak = rms;
        boolean isVoiced = rms > Math.max(floor * 5, 0.004);
        liveLevel = Math.min(1, rms * 8);
        liveSeq++;
        if (rms > 0.02) loudRun++;
        else {
            long now = System.currentTimeMillis();
            if (loudRun >= 4 && rms < 0.0015 && now - lastDropout > 1000) { dropouts++; lastDropout = now; Log.i(TAG, "mic dropout"); }
            loudRun = 0;
        }
        if (!isVoiced) { lastMidi = -1; liveNote = ""; liveMidi = -1; return; }
        voiced++;
        float[] half = yinHalf;                                       // 22 kHz is plenty for voice pitch
        for (int i = 0; i < half.length; i++) half[i] = (x[2 * i] + x[2 * i + 1]) * 0.5f;
        double f = yin();
        if (f <= 0) { lastMidi = -1; liveMidi = -1; return; }
        double midi = 69 + 12 * Math.log(f / 440.0) / Math.log(2);
        liveMidi = midi;
        int nearest = (int) Math.round(midi);
        sumCents += Math.abs(midi - nearest) * 100;
        pitched++;
        if (lastMidi >= 0 && Math.abs(nearest - lastMidi) == 0) held++;
        lastMidi = nearest;
        liveNote = NOTES[((nearest % 12) + 12) % 12] + (nearest / 12 - 1);
    }

    private static final String[] NOTES = {"C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"};

    // YIN at 22.05 kHz. Buffers are reused (only the recorder thread touches them) so nothing is
    // allocated per block. The difference function is computed lazily, one lag at a time, and stops
    // as soon as the pitch lag is found: a 300 Hz voice needs ~75 lags instead of all 275. Results
    // are identical to computing every lag up front.
    private static final int YIN_RATE = RATE / 2, YIN_MIN_LAG = YIN_RATE / 1000, YIN_MAX_LAG = YIN_RATE / 80;
    private final float[] yinHalf = new float[BLOCK / 2];
    private final double[] yinCm = new double[YIN_MAX_LAG + 2];
    private int yinComputed;
    private double yinRunning;

    /** Fills yinCm (cumulative-mean-normalised difference) up to lag k. */
    private void yinEnsure(int k) {
        final float[] x = yinHalf;
        final int n = x.length - YIN_MAX_LAG;
        while (yinComputed < k) {
            int lag = ++yinComputed;
            double s0 = 0, s1 = 0, s2 = 0, s3 = 0;            // 4 accumulators: lets the in-order A53 overlap work
            int i = 0;
            for (; i + 3 < n; i += 4) {
                double d0 = x[i] - x[i + lag], d1 = x[i + 1] - x[i + 1 + lag];
                double d2 = x[i + 2] - x[i + 2 + lag], d3 = x[i + 3] - x[i + 3 + lag];
                s0 += d0 * d0; s1 += d1 * d1; s2 += d2 * d2; s3 += d3 * d3;
            }
            for (; i < n; i++) { double d = x[i] - x[i + lag]; s0 += d * d; }
            double s = (s0 + s1) + (s2 + s3);
            yinRunning += s;
            yinCm[lag] = yinRunning == 0 ? 1 : s * lag / yinRunning;
        }
    }

    /** YIN pitch detector on yinHalf; returns Hz (80-1000 Hz voice range) or -1 if unclear. */
    private double yin() {
        final double[] cm = yinCm;
        yinComputed = 0; yinRunning = 0; cm[0] = 1;
        int best = -1;
        for (int lag = YIN_MIN_LAG; lag < YIN_MAX_LAG; lag++) {
            yinEnsure(lag);
            if (cm[lag] < 0.15) {
                while (lag + 1 < YIN_MAX_LAG) { yinEnsure(lag + 1); if (cm[lag + 1] < cm[lag]) lag++; else break; }
                best = lag; break;
            }
        }
        if (best < 0) return -1;
        yinEnsure(best + 1);
        // parabolic interpolation for sub-sample accuracy
        double a = cm[best - 1], b = cm[best], c = cm[best + 1], denom = a - 2 * b + c;
        double shift = denom == 0 ? 0 : 0.5 * (a - c) / denom;
        return YIN_RATE / (best + shift);
    }

    private JSONObject result() {
        JSONObject o = new JSONObject();
        try {
            double secs = total * (double) BLOCK / RATE;
            double voicedFrac = total == 0 ? 0 : voiced / (double) total;
            double avgCents = pitched == 0 ? 25 : sumCents / pitched;
            double singing = Math.min(1, voicedFrac / 0.45);                  // ~45% of a song is sung
            double inTune = clamp((25 - avgCents) / 15);                       // 10c or less = perfect, 25c = random
            double steady = pitched < 2 ? 0 : clamp((held / (double) pitched) / 0.6);
            boolean heard = micOk && voicedFrac >= 0.05 && pitched >= 10;
            int score = heard ? (int) Math.round(100 * (0.5 * singing + 0.35 * inTune + 0.15 * steady)) : 0;
            o.put("score", score).put("heard", heard).put("mic", micOk)
             .put("singing", Math.round(singing * 100)).put("inTune", Math.round(inTune * 100)).put("steady", Math.round(steady * 100))
             .put("avgCents", Math.round(avgCents)).put("seconds", Math.round(secs))
             .put("voicedPct", Math.round(voicedFrac * 100)).put("dropouts", dropouts);
        } catch (Exception ignored) {}
        return o;
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }
}
