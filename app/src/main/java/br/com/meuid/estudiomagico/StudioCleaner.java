package br.com.meuid.estudiomagico;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * Limpeza de áudio estilo estúdio, 100% offline e sem IA.
 *
 * Cadeia de processamento (DSP clássico):
 *  1. Filtro passa-alta (tira o "bufo" e vibração de mesa);
 *  2. Redução de ruído espectral: aprende o ruído dos 2 primeiros segundos
 *     (silêncio de calibração) e dos trechos mais quietos da gravação, e
 *     subtrai esse perfil frequência por frequência (STFT 2048/512);
 *  3. Equalização de voz (presença em 3,2 kHz e brilho em 8 kHz);
 *  4. Compressor (iguala trechos baixos e altos) + limitador macio;
 *  5. Normalização de volume para padrão de podcast/vídeo;
 *  6. Corte automático do silêncio do começo (calibração) e do fim.
 *
 * É Java puro (sem Android), então dá para testar fora do celular.
 */
public class StudioCleaner {

    public static final int LEVE = 0;
    public static final int MEDIA = 1;
    public static final int FORTE = 2;

    private static final int FFT_SIZE = 2048;
    private static final int HOP = 512;
    private static final int BINS = FFT_SIZE / 2 + 1;

    public interface Progress {
        void onProgress(int percent);
    }

    public static class Stats {
        public double durationSeconds;
        public double cleanedSeconds;
        public double noiseReductionDb;
        public double finalGainDb;
        public float[] waveformPeaks = new float[60];
    }

    // ------------------------------------------------------------------
    //  API principal
    // ------------------------------------------------------------------
    public Stats clean(File inputWav, File outputWav, int intensity,
                       Progress progress) throws IOException {
        WavInfo info = readWavInfo(inputWav);
        int sampleRate = info.sampleRate;
        long totalSamples = info.samples;
        if (totalSamples < sampleRate / 2) {
            throw new IOException("Gravação muito curta.");
        }

        float alpha;
        float floor;
        if (intensity == LEVE)       { alpha = 0.70f; floor = 0.18f; }
        else if (intensity == FORTE) { alpha = 1.70f; floor = 0.045f; }
        else                         { alpha = 1.15f; floor = 0.10f; }

        // ---------- Passo 1: aprender o ruído e achar a fala ----------
        float[] noiseProfile = new float[BINS];
        float[] firstSum = new float[BINS];
        int firstFrames = 0;
        ArrayList<float[]> sampledMags = new ArrayList<float[]>();
        long totalFrames = Math.max(1, totalSamples / HOP);
        int sampleEvery = (int) Math.max(1, totalFrames / 4000);
        double firstRmsSum = 0;
        int firstRmsCount = 0;
        ArrayList<Float> frameRmsList = new ArrayList<Float>();
        float[] peaks = new float[60];

        FrameReader reader = new FrameReader(inputWav, info, sampleRate);
        float[] frame;
        long frameIndex = 0;
        float[] re = new float[FFT_SIZE];
        float[] im = new float[FFT_SIZE];
        float[] window = hannWindow();
        while ((frame = reader.nextFrame()) != null) {
            long frameStart = frameIndex * HOP;
            double rms = rms(frame);
            if (frameIndex % 4 == 0) frameRmsList.add((float) rms);
            if (frameStart < (long) (sampleRate * 1.8)) {
                firstRmsSum += rms;
                firstRmsCount++;
            }
            int peakBucket = (int) Math.min(59,
                    frameStart * 60 / Math.max(1, totalSamples));
            float peak = 0;
            for (float v : frame) peak = Math.max(peak, Math.abs(v));
            peaks[peakBucket] = Math.max(peaks[peakBucket], peak);

            boolean isFirst = frameStart < (long) (sampleRate * 1.8);
            if (isFirst || frameIndex % sampleEvery == 0) {
                float[] mag = magnitude(frame, window, re, im);
                if (isFirst) {
                    for (int b = 0; b < BINS; b++) firstSum[b] += mag[b];
                    firstFrames++;
                }
                if (frameIndex % sampleEvery == 0 && sampledMags.size() < 4200) {
                    sampledMags.add(mag);
                }
            }
            frameIndex++;
            if (progress != null && frameIndex % 200 == 0) {
                progress.onProgress((int) (30 * frameIndex / totalFrames));
            }
        }
        reader.close();

        // Perfil de ruído: combina a calibração inicial com o percentil
        // baixo da gravação inteira (protege se a pessoa falou na calibração).
        float[] column = new float[Math.max(1, sampledMags.size())];
        for (int b = 0; b < BINS; b++) {
            float firstMean = firstFrames > 0 ? firstSum[b] / firstFrames : 0f;
            float p10 = 0f;
            if (!sampledMags.isEmpty()) {
                for (int i = 0; i < sampledMags.size(); i++) {
                    column[i] = sampledMags.get(i)[b];
                }
                Arrays.sort(column, 0, sampledMags.size());
                p10 = column[(int) (sampledMags.size() * 0.10)];
            }
            float fromQuiet = p10 * 1.6f;
            noiseProfile[b] = (firstFrames > 0)
                    ? Math.min(firstMean, Math.max(fromQuiet, firstMean * 0.35f))
                    : fromQuiet;
        }
        sampledMags.clear();

        // Onde a fala começa e termina (para cortar os silêncios)
        double noiseRms = firstRmsCount > 0 ? firstRmsSum / firstRmsCount : 0.001;
        if (!frameRmsList.isEmpty()) {
            float[] sorted = new float[frameRmsList.size()];
            for (int i = 0; i < sorted.length; i++) sorted[i] = frameRmsList.get(i);
            Arrays.sort(sorted);
            double p10rms = sorted[(int) (sorted.length * 0.10)];
            noiseRms = Math.min(noiseRms, Math.max(p10rms * 1.5, noiseRms * 0.3));
        }
        double speechThreshold = Math.max(noiseRms * 3.0, 0.004);
        long firstSpeech = -1;
        long lastSpeech = -1;
        for (int i = 0; i < frameRmsList.size(); i++) {
            if (frameRmsList.get(i) > speechThreshold) {
                long pos = (long) i * 4 * HOP;
                if (firstSpeech < 0) firstSpeech = pos;
                lastSpeech = pos;
            }
        }
        long trimStart = 0;
        long trimEnd = totalSamples;
        if (firstSpeech > 0) {
            trimStart = Math.max(0, firstSpeech - sampleRate * 35 / 100);
            trimEnd = Math.min(totalSamples,
                    lastSpeech + HOP * 4 + sampleRate / 2);
            if (trimEnd - trimStart < sampleRate / 2) {
                trimStart = 0;
                trimEnd = totalSamples;
            }
        }

        // ---------- Passo 2: limpar, equalizar e comprimir ----------
        File temp = new File(outputWav.getParentFile(),
                outputWav.getName() + ".tmp.wav");
        Biquad presence = Biquad.peaking(sampleRate, 3200, 0.9, 2.0);
        Biquad brightness = Biquad.highShelf(sampleRate, 8000, 0.7, 1.5);
        Compressor compressor = new Compressor(sampleRate);
        float[] gainSmooth = new float[BINS];
        Arrays.fill(gainSmooth, 1f);
        float[] ola = new float[FFT_SIZE];
        float[] olaNorm = new float[FFT_SIZE];

        double outPeak = 0;
        double outRmsSum = 0;
        long outCount = 0;
        double silenceOutSum = 0;
        long silenceOutCount = 0;

        WavWriter writer = new WavWriter(temp, sampleRate);
        reader = new FrameReader(inputWav, info, sampleRate);
        frameIndex = 0;
        long emitted = 0;
        boolean done = false;
        while (!done) {
            frame = reader.nextFrame();
            if (frame == null) {
                frame = new float[FFT_SIZE]; // zeros para esvaziar o OLA
                if (emitted >= totalSamples) done = true;
            }
            // STFT + ganho espectral
            for (int i = 0; i < FFT_SIZE; i++) {
                re[i] = frame[i] * window[i];
                im[i] = 0f;
            }
            fft(re, im, false);
            float[] gains = new float[BINS];
            for (int b = 0; b < BINS; b++) {
                float mag = (float) Math.sqrt(re[b] * re[b] + im[b] * im[b]);
                float noise = noiseProfile[b];
                float target;
                if (mag <= 1e-9f) {
                    target = floor;
                } else {
                    target = 1f - alpha * noise / mag;
                    if (target < floor) target = floor;
                    if (target > 1f) target = 1f;
                }
                // Abaixo de ~70 Hz é só vibração: corta forte.
                double freq = (double) b * sampleRate / FFT_SIZE;
                if (freq < 70) target = Math.min(target, 0.05f);
                gains[b] = target;
            }
            // Suaviza entre frequências vizinhas (menos "ruído musical")
            float[] gainsFreq = new float[BINS];
            for (int b = 0; b < BINS; b++) {
                float a = gains[Math.max(0, b - 1)];
                float c = gains[Math.min(BINS - 1, b + 1)];
                gainsFreq[b] = (a + 2f * gains[b] + c) * 0.25f;
            }
            for (int b = 0; b < BINS; b++) {
                float target = gainsFreq[b];
                float prev = gainSmooth[b];
                // Fecha rápido quando o ruído domina, abre suave na voz.
                float coef = target < prev ? 0.55f : 0.18f;
                float g = prev + (target - prev) * coef;
                gainSmooth[b] = g;
                re[b] *= g;
                im[b] *= g;
                if (b > 0 && b < FFT_SIZE / 2) {
                    re[FFT_SIZE - b] *= g;
                    im[FFT_SIZE - b] *= g;
                }
            }
            fft(re, im, true);
            for (int i = 0; i < FFT_SIZE; i++) {
                ola[i] += re[i] * window[i];
                olaNorm[i] += window[i] * window[i];
            }
            // Emite um salto (hop) já completo
            for (int i = 0; i < HOP; i++) {
                float sample = olaNorm[i] > 1e-6f ? ola[i] / olaNorm[i] : 0f;
                sample = presence.process(sample);
                sample = brightness.process(sample);
                sample = compressor.process(sample);
                long pos = emitted;
                if (pos < sampleRate * 2L) {
                    silenceOutSum += (double) sample * sample;
                    silenceOutCount++;
                }
                if (pos >= trimStart && pos < trimEnd) {
                    writer.write(sample);
                    outPeak = Math.max(outPeak, Math.abs(sample));
                    outRmsSum += (double) sample * sample;
                    outCount++;
                }
                emitted++;
            }
            System.arraycopy(ola, HOP, ola, 0, FFT_SIZE - HOP);
            System.arraycopy(olaNorm, HOP, olaNorm, 0, FFT_SIZE - HOP);
            Arrays.fill(ola, FFT_SIZE - HOP, FFT_SIZE, 0f);
            Arrays.fill(olaNorm, FFT_SIZE - HOP, FFT_SIZE, 0f);

            frameIndex++;
            if (progress != null && frameIndex % 200 == 0) {
                progress.onProgress(30 + (int) Math.min(58,
                        58 * frameIndex / totalFrames));
            }
            if (emitted > totalSamples + FFT_SIZE) done = true;
        }
        reader.close();
        writer.close();

        // ---------- Passo 3: normalizar o volume ----------
        double outRms = outCount > 0 ? Math.sqrt(outRmsSum / outCount) : 0;
        double targetRms = Math.pow(10, -19.0 / 20.0); // ~ padrão de podcast
        double gain = 1.0;
        if (outRms > 1e-6 && outPeak > 1e-6) {
            gain = targetRms / outRms;
            double maxByPeak = 0.89 / outPeak;
            if (gain > maxByPeak) gain = maxByPeak;
            if (gain > 4.0) gain = 4.0;    // no máximo +12 dB
            if (gain < 0.5) gain = 0.5;
        }
        scaleWav(temp, outputWav, gain);
        //noinspection ResultOfMethodCallIgnored
        temp.delete();
        if (progress != null) progress.onProgress(100);

        Stats stats = new Stats();
        stats.durationSeconds = (double) totalSamples / sampleRate;
        stats.cleanedSeconds = (double) Math.max(0, trimEnd - trimStart) / sampleRate;
        stats.finalGainDb = 20 * Math.log10(Math.max(gain, 1e-9));
        double silenceOutRms = silenceOutCount > 0
                ? Math.sqrt(silenceOutSum / silenceOutCount) * gain : 0;
        double inSilenceRms = firstRmsCount > 0 ? firstRmsSum / firstRmsCount : 0;
        if (inSilenceRms > 1e-7 && silenceOutRms > 1e-7) {
            double red = 20 * Math.log10(inSilenceRms / silenceOutRms);
            stats.noiseReductionDb = Math.max(0, Math.min(30, red));
        }
        stats.waveformPeaks = peaks;
        return stats;
    }

    // ------------------------------------------------------------------
    //  Leitura em quadros com passa-alta
    // ------------------------------------------------------------------
    private static class WavInfo {
        int sampleRate;
        long samples;
        long dataOffset;
    }

    private static WavInfo readWavInfo(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            byte[] header = new byte[44];
            raf.readFully(header);
            if (header[0] != 'R' || header[1] != 'I' || header[8] != 'W') {
                throw new IOException("Arquivo WAV inválido.");
            }
            WavInfo info = new WavInfo();
            info.sampleRate = leInt(header, 24);
            info.dataOffset = 44;
            info.samples = Math.max(0, (raf.length() - 44) / 2);
            return info;
        } finally {
            raf.close();
        }
    }

    private static int leInt(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static class FrameReader {
        private final DataInputStream in;
        private final Biquad highPass;
        private final float[] buffer = new float[FFT_SIZE];
        private long remaining;
        private boolean started = false;
        private boolean exhausted = false;

        FrameReader(File file, WavInfo info, int sampleRate) throws IOException {
            FileInputStream fis = new FileInputStream(file);
            //noinspection ResultOfMethodCallIgnored
            fis.skip(info.dataOffset);
            in = new DataInputStream(new BufferedInputStream(fis, 65536));
            highPass = Biquad.highPass(sampleRate, 75, 0.707);
            remaining = info.samples;
        }

        /** Próximo quadro de 2048 amostras (salto de 512), ou null no fim. */
        float[] nextFrame() throws IOException {
            if (exhausted) return null;
            if (!started) {
                started = true;
                for (int i = 0; i < FFT_SIZE; i++) buffer[i] = readSample();
            } else {
                System.arraycopy(buffer, HOP, buffer, 0, FFT_SIZE - HOP);
                for (int i = FFT_SIZE - HOP; i < FFT_SIZE; i++) {
                    buffer[i] = readSample();
                }
            }
            if (remaining <= -FFT_SIZE) {
                exhausted = true;
                return null;
            }
            return buffer.clone();
        }

        private float readSample() throws IOException {
            if (remaining <= 0) {
                remaining--;
                return 0f;
            }
            remaining--;
            int lo = in.read();
            int hi = in.read();
            if (lo < 0 || hi < 0) return 0f;
            short s = (short) ((hi << 8) | lo);
            return highPass.process(s / 32768f);
        }

        void close() {
            try { in.close(); } catch (IOException ignored) { }
        }
    }

    // ------------------------------------------------------------------
    //  Escrita de WAV
    // ------------------------------------------------------------------
    static class WavWriter {
        private final File file;
        private final int sampleRate;
        private final DataOutputStream out;
        private long samples = 0;

        WavWriter(File file, int sampleRate) throws IOException {
            this.file = file;
            this.sampleRate = sampleRate;
            out = new DataOutputStream(new BufferedOutputStream(
                    new FileOutputStream(file), 65536));
            out.write(new byte[44]); // cabeçalho preenchido no fechamento
        }

        void write(float sample) throws IOException {
            if (sample > 1f) sample = 1f;
            if (sample < -1f) sample = -1f;
            short s = (short) (sample * 32767f);
            out.write(s & 0xFF);
            out.write((s >> 8) & 0xFF);
            samples++;
        }

        void close() throws IOException {
            out.close();
            RandomAccessFile raf = new RandomAccessFile(file, "rw");
            try {
                long dataBytes = samples * 2;
                raf.seek(0);
                raf.writeBytes("RIFF");
                writeLeInt(raf, 36 + dataBytes);
                raf.writeBytes("WAVEfmt ");
                writeLeInt(raf, 16);
                writeLeShort(raf, 1);            // PCM
                writeLeShort(raf, 1);            // mono
                writeLeInt(raf, sampleRate);
                writeLeInt(raf, sampleRate * 2L);
                writeLeShort(raf, 2);
                writeLeShort(raf, 16);
                raf.writeBytes("data");
                writeLeInt(raf, dataBytes);
            } finally {
                raf.close();
            }
        }

        private static void writeLeInt(RandomAccessFile raf, long v)
                throws IOException {
            raf.write((int) (v & 0xFF));
            raf.write((int) ((v >> 8) & 0xFF));
            raf.write((int) ((v >> 16) & 0xFF));
            raf.write((int) ((v >> 24) & 0xFF));
        }

        private static void writeLeShort(RandomAccessFile raf, int v)
                throws IOException {
            raf.write(v & 0xFF);
            raf.write((v >> 8) & 0xFF);
        }
    }

    private static void scaleWav(File input, File output, double gain)
            throws IOException {
        WavInfo info = readWavInfo(input);
        DataInputStream in = new DataInputStream(new BufferedInputStream(
                new FileInputStream(input), 65536));
        try {
            //noinspection ResultOfMethodCallIgnored
            in.skip(info.dataOffset);
            WavWriter writer = new WavWriter(output, info.sampleRate);
            try {
                for (long i = 0; i < info.samples; i++) {
                    int lo = in.read();
                    int hi = in.read();
                    if (lo < 0 || hi < 0) break;
                    short s = (short) ((hi << 8) | lo);
                    writer.write((float) (s / 32768.0 * gain));
                }
            } finally {
                writer.close();
            }
        } finally {
            in.close();
        }
    }

    // ------------------------------------------------------------------
    //  DSP: FFT, janela, biquads e compressor
    // ------------------------------------------------------------------
    private static float[] hannWindow() {
        float[] w = new float[FFT_SIZE];
        for (int i = 0; i < FFT_SIZE; i++) {
            w[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / FFT_SIZE));
        }
        return w;
    }

    private static float[] magnitude(float[] frame, float[] window,
                                     float[] re, float[] im) {
        for (int i = 0; i < FFT_SIZE; i++) {
            re[i] = frame[i] * window[i];
            im[i] = 0f;
        }
        fft(re, im, false);
        float[] mag = new float[BINS];
        for (int b = 0; b < BINS; b++) {
            mag[b] = (float) Math.sqrt(re[b] * re[b] + im[b] * im[b]);
        }
        return mag;
    }

    private static double rms(float[] frame) {
        double sum = 0;
        for (float v : frame) sum += (double) v * v;
        return Math.sqrt(sum / frame.length);
    }

    /** FFT iterativa (Cooley-Tukey) no lugar. */
    static void fft(float[] re, float[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float tr = re[i]; re[i] = re[j]; re[j] = tr;
                float ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = 2 * Math.PI / len * (inverse ? 1 : -1);
            float wRe = (float) Math.cos(ang);
            float wIm = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float curRe = 1f, curIm = 0f;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k;
                    int b = i + k + len / 2;
                    float vRe = re[b] * curRe - im[b] * curIm;
                    float vIm = re[b] * curIm + im[b] * curRe;
                    re[b] = re[a] - vRe;
                    im[b] = im[a] - vIm;
                    re[a] += vRe;
                    im[a] += vIm;
                    float nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
        if (inverse) {
            for (int i = 0; i < n; i++) {
                re[i] /= n;
                im[i] /= n;
            }
        }
    }

    static class Biquad {
        private double b0, b1, b2, a1, a2;
        private double x1, x2, y1, y2;

        float process(float x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x;
            y2 = y1; y1 = y;
            return (float) y;
        }

        static Biquad highPass(int sr, double freq, double q) {
            double w = 2 * Math.PI * freq / sr;
            double alpha = Math.sin(w) / (2 * q);
            double cos = Math.cos(w);
            Biquad f = new Biquad();
            double a0 = 1 + alpha;
            f.b0 = ((1 + cos) / 2) / a0;
            f.b1 = (-(1 + cos)) / a0;
            f.b2 = ((1 + cos) / 2) / a0;
            f.a1 = (-2 * cos) / a0;
            f.a2 = (1 - alpha) / a0;
            return f;
        }

        static Biquad peaking(int sr, double freq, double q, double gainDb) {
            double a = Math.pow(10, gainDb / 40);
            double w = 2 * Math.PI * freq / sr;
            double alpha = Math.sin(w) / (2 * q);
            double cos = Math.cos(w);
            Biquad f = new Biquad();
            double a0 = 1 + alpha / a;
            f.b0 = (1 + alpha * a) / a0;
            f.b1 = (-2 * cos) / a0;
            f.b2 = (1 - alpha * a) / a0;
            f.a1 = (-2 * cos) / a0;
            f.a2 = (1 - alpha / a) / a0;
            return f;
        }

        static Biquad highShelf(int sr, double freq, double q, double gainDb) {
            double a = Math.pow(10, gainDb / 40);
            double w = 2 * Math.PI * freq / sr;
            double alpha = Math.sin(w) / (2 * q);
            double cos = Math.cos(w);
            double sqrtA = Math.sqrt(a);
            Biquad f = new Biquad();
            double a0 = (a + 1) - (a - 1) * cos + 2 * sqrtA * alpha;
            f.b0 = a * ((a + 1) + (a - 1) * cos + 2 * sqrtA * alpha) / a0;
            f.b1 = -2 * a * ((a - 1) + (a + 1) * cos) / a0;
            f.b2 = a * ((a + 1) + (a - 1) * cos - 2 * sqrtA * alpha) / a0;
            f.a1 = 2 * ((a - 1) - (a + 1) * cos) / a0;
            f.a2 = ((a + 1) - (a - 1) * cos - 2 * sqrtA * alpha) / a0;
            return f;
        }
    }

    static class Compressor {
        private final double attackCoef;
        private final double releaseCoef;
        private final double gainAttackCoef;
        private final double gainReleaseCoef;
        private double envelope = 0;
        private double gainDb = 0;
        private static final double THRESHOLD_DB = -20;
        private static final double RATIO = 3.0;
        private static final double MAKEUP_DB = 3.0;

        Compressor(int sampleRate) {
            attackCoef = Math.exp(-1.0 / (0.005 * sampleRate));
            releaseCoef = Math.exp(-1.0 / (0.180 * sampleRate));
            gainAttackCoef = Math.exp(-1.0 / (0.010 * sampleRate));
            gainReleaseCoef = Math.exp(-1.0 / (0.200 * sampleRate));
        }

        float process(float x) {
            double abs = Math.abs(x);
            double coef = abs > envelope ? attackCoef : releaseCoef;
            envelope = coef * envelope + (1 - coef) * abs;
            double envDb = 20 * Math.log10(Math.max(envelope, 1e-9));
            double targetGainDb = 0;
            if (envDb > THRESHOLD_DB) {
                targetGainDb = (THRESHOLD_DB + (envDb - THRESHOLD_DB) / RATIO)
                        - envDb;
            }
            double gCoef = targetGainDb < gainDb
                    ? gainAttackCoef : gainReleaseCoef;
            gainDb = gCoef * gainDb + (1 - gCoef) * targetGainDb;
            double y = x * Math.pow(10, (gainDb + MAKEUP_DB) / 20);
            // Limitador macio com teto em -1 dB
            double ay = Math.abs(y);
            if (ay > 0.75) {
                y = Math.signum(y) * (0.75 + 0.14 * Math.tanh((ay - 0.75) / 0.14));
            }
            return (float) y;
        }
    }

    /** Teste fora do celular: java StudioCleaner entrada.wav saida.wav [0|1|2] */
    public static void main(String[] args) throws Exception {
        int intensity = args.length > 2 ? Integer.parseInt(args[2]) : MEDIA;
        Stats s = new StudioCleaner().clean(new File(args[0]), new File(args[1]),
                intensity, null);
        System.out.printf("duracao=%.2fs limpo=%.2fs reducaoRuido=%.1fdB ganho=%.1fdB%n",
                s.durationSeconds, s.cleanedSeconds, s.noiseReductionDb,
                s.finalGainDb);
    }
}
