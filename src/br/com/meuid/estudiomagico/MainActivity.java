package br.com.meuid.estudiomagico;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.audiofx.NoiseSuppressor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

/**
 * Estúdio Mágico v1.1 — gravador de voz com limpeza de ruído estilo estúdio,
 * 100% offline e sem IA. Feito e otimizado para o Galaxy M55
 * (funciona do Android 8 em diante).
 *
 * Visual sóbrio de terminal: fundo preto puro, fonte monoespaçada e verde
 * fósforo, a pedido do Meuid depois de aprovar a v1.0 no M55.
 *
 * Fluxo: toque em gravar, fique 2 segundos em silêncio (o app aprende o
 * ruído do ambiente), fale normalmente e toque para parar. O app limpa,
 * equaliza, comprime e normaliza sozinho, guardando também o original
 * para comparar o antes e o depois.
 */
public class MainActivity extends Activity {

    private static final int REQ_MIC = 7;
    private static final int SAMPLE_RATE = 48000;
    private static final int MAX_SECONDS = 5 * 60;

    private static final int STATE_IDLE = 0;
    private static final int STATE_RECORDING = 1;
    private static final int STATE_PROCESSING = 2;
    private static final int STATE_READY = 3;

    // interface
    private TextView statusLabel;
    private TextView timerLabel;
    private TextView infoLabel;
    private RecordButtonView recordButton;
    private WaveView waveView;
    private Button[] modeButtons = new Button[2];
    private Button[] intensityButtons = new Button[3];
    private Button playOriginalButton;
    private Button playCleanButton;
    private Button shareButton;
    private Button saveButton;
    private SeekBar playSeek;
    private final Handler uiHandler = new Handler();

    // estado
    private volatile int state = STATE_IDLE;
    private volatile boolean recording = false;
    private volatile float currentLevel = 0f;
    private volatile long recordedSamples = 0;
    private int captureMode = 0;      // 0 = qualidade máxima, 1 = voz pura
    private int intensity = StudioCleaner.MEDIA;
    private File originalFile;
    private File cleanFile;
    private String captureInfo = "";
    private boolean savedToMusic = false;

    // reprodução
    private MediaPlayer player;
    private File playingFile;
    private boolean seeking = false;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (state == STATE_RECORDING) {
                double seconds = recordedSamples / (double) SAMPLE_RATE;
                timerLabel.setText(formatTime(seconds));
                waveView.setLiveLevel(currentLevel);
                if (seconds < 2.0) {
                    statusLabel.setText("[calibrando] aprendendo o ruido... silencio");
                    statusLabel.setTextColor(Color.parseColor("#FFB000"));
                } else {
                    statusLabel.setText("[rec] pode falar_");
                    statusLabel.setTextColor(Color.parseColor("#33FF66"));
                }
                recordButton.setRecording(true);
                recordButton.invalidate();
            }
            if (player != null && !seeking) {
                try {
                    if (player.isPlaying()) {
                        playSeek.setProgress(player.getCurrentPosition());
                    }
                } catch (Exception ignored) { }
            }
            uiHandler.postDelayed(this, 120);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        setContentView(buildLayout());
        uiHandler.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (state == STATE_RECORDING) stopRecordingAndClean();
        if (player != null && player.isPlaying()) {
            player.pause();
            updatePlayButtons();
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(ticker);
        releasePlayer();
        super.onDestroy();
    }

    // =====================================================================
    //  Tela
    // =====================================================================
    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private TextView text(String s, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(bold ? Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                : Typeface.MONOSPACE);
        return t;
    }

    private GradientDrawable termBox(int fill, int border) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(4));
        d.setStroke(dp(1), border);
        return d;
    }

    private Button pillButton(String label, int color) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTextColor(Color.parseColor("#C8E6C9"));
        b.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        b.setAllCaps(false);
        b.setBackground(termBox(Color.parseColor("#050805"),
                Color.parseColor("#2E5B34")));
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        return b;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(termBox(Color.parseColor("#050805"),
                Color.parseColor("#1F3D24")));
        return c;
    }

    private LinearLayout.LayoutParams matchWrap(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private View buildLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.BLACK);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(20), dp(22), dp(20), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));

        TextView prompt = text("meuid@m55:~/estudio$", 13,
                Color.parseColor("#5F7A63"), false);
        prompt.setGravity(Gravity.LEFT);
        root.addView(prompt, matchWrap(0));
        TextView title = text("> estudio-magico --limpar-ruido", 19,
                Color.parseColor("#33FF66"), true);
        title.setGravity(Gravity.LEFT);
        title.setPadding(0, dp(6), 0, 0);
        root.addView(title, matchWrap(0));
        TextView subtitle = text("# grave a voz; o ruido sai sozinho_",
                13, Color.parseColor("#8A9A8B"), false);
        subtitle.setGravity(Gravity.LEFT);
        subtitle.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitle, matchWrap(0));

        // modo de captura
        LinearLayout modeCard = card();
        TextView modeTitle = text("$ modo --captura", 14,
                Color.parseColor("#33FF66"), true);
        modeTitle.setGravity(Gravity.LEFT);
        modeCard.addView(modeTitle);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] modes = {"[ qualidade-maxima ]", "[ voz-pura ]"};
        for (int i = 0; i < modes.length; i++) {
            final int idx = i;
            Button b = pillButton(modes[i], Color.parseColor("#6D28D9"));
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(0, dp(50), 1f);
            if (i > 0) lp.leftMargin = dp(10);
            lp.topMargin = dp(8);
            modeRow.addView(b, lp);
            modeButtons[i] = b;
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (state == STATE_RECORDING || state == STATE_PROCESSING) return;
                    captureMode = idx;
                    refreshChips();
                }
            });
        }
        modeCard.addView(modeRow);
        TextView modeHint = text(
                "# qualidade-maxima: redutor do Galaxy + nossa limpeza\n"
                        + "# voz-pura: sem ajuda do aparelho, so a nossa limpeza",
                12, Color.parseColor("#8A9A8B"), false);
        modeHint.setGravity(Gravity.LEFT);
        modeHint.setPadding(0, dp(8), 0, 0);
        modeCard.addView(modeHint);
        root.addView(modeCard, matchWrap(0));

        // onda / nível
        waveView = new WaveView();
        LinearLayout.LayoutParams waveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(92));
        waveLp.topMargin = dp(16);
        root.addView(waveView, waveLp);

        timerLabel = text("00:00", 34, Color.parseColor("#33FF66"), true);
        timerLabel.setPadding(0, dp(6), 0, 0);
        root.addView(timerLabel);

        recordButton = new RecordButtonView();
        recordButton.setContentDescription("Botão de gravar. Toque para gravar ou parar.");
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(92));
        recLp.gravity = Gravity.CENTER_HORIZONTAL;
        recLp.topMargin = dp(8);
        root.addView(recordButton, recLp);
        recordButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (state == STATE_RECORDING) stopRecordingAndClean();
                else if (state != STATE_PROCESSING) startWithPermission();
            }
        });

        statusLabel = text("> pronto. toque em [ gravar ]", 15,
                Color.parseColor("#C8E6C9"), true);
        statusLabel.setGravity(Gravity.LEFT);
        statusLabel.setPadding(0, dp(8), 0, dp(4));
        root.addView(statusLabel);

        infoLabel = text("", 12, Color.parseColor("#8A9A8B"), false);
        infoLabel.setGravity(Gravity.LEFT);
        root.addView(infoLabel, matchWrap(0));

        // força da limpeza
        TextView intTitle = text("$ limpeza --forca", 14,
                Color.parseColor("#33FF66"), true);
        intTitle.setGravity(Gravity.LEFT);
        intTitle.setPadding(0, dp(16), 0, dp(8));
        root.addView(intTitle);
        LinearLayout intRow = new LinearLayout(this);
        intRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"[ leve ]", "[ media ]", "[ forte ]"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button b = pillButton(names[i], Color.parseColor("#6D28D9"));
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(0, dp(50), 1f);
            if (i > 0) lp.leftMargin = dp(10);
            intRow.addView(b, lp);
            intensityButtons[i] = b;
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (state == STATE_RECORDING || state == STATE_PROCESSING) return;
                    intensity = idx;
                    refreshChips();
                    if (state == STATE_READY && originalFile != null
                            && originalFile.exists()) {
                        cleanRecording();
                    }
                }
            });
        }
        root.addView(intRow, matchWrap(0));

        // antes / depois
        LinearLayout playRow = new LinearLayout(this);
        playRow.setOrientation(LinearLayout.HORIZONTAL);
        playOriginalButton = pillButton("> original", Color.parseColor("#334155"));
        playCleanButton = pillButton("> limpo", Color.parseColor("#059669"));
        LinearLayout.LayoutParams p1 =
                new LinearLayout.LayoutParams(0, dp(56), 1f);
        LinearLayout.LayoutParams p2 =
                new LinearLayout.LayoutParams(0, dp(56), 1f);
        p2.leftMargin = dp(10);
        playRow.addView(playOriginalButton, p1);
        playRow.addView(playCleanButton, p2);
        LinearLayout.LayoutParams playLp = matchWrap(18);
        root.addView(playRow, playLp);
        playOriginalButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePlay(originalFile); }
        });
        playCleanButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { togglePlay(cleanFile); }
        });

        playSeek = new SeekBar(this);
        playSeek.setMax(1000);
        playSeek.setPadding(dp(8), dp(12), dp(8), dp(4));
        if (Build.VERSION.SDK_INT >= 21) {
            playSeek.setProgressTintList(android.content.res.ColorStateList
                    .valueOf(Color.parseColor("#33FF66")));
            playSeek.setThumbTintList(android.content.res.ColorStateList
                    .valueOf(Color.WHITE));
        }
        playSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && player != null) {
                    try { player.seekTo(p); } catch (Exception ignored) { }
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar s) { seeking = false; }
        });
        root.addView(playSeek, matchWrap(2));

        // compartilhar / salvar
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        shareButton = pillButton("[ compartilhar ]", Color.parseColor("#2563EB"));
        saveButton = pillButton("[ salvar-musica ]", Color.parseColor("#7C3AED"));
        LinearLayout.LayoutParams a1 =
                new LinearLayout.LayoutParams(0, dp(54), 1f);
        LinearLayout.LayoutParams a2 =
                new LinearLayout.LayoutParams(0, dp(54), 1f);
        a2.leftMargin = dp(10);
        actionRow.addView(shareButton, a1);
        actionRow.addView(saveButton, a2);
        root.addView(actionRow, matchWrap(10));
        shareButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shareClean(); }
        });
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveToMusic(); }
        });

        // dicas
        LinearLayout tip = card();
        TextView tipText = text(
                "# dica: 2s de silencio ao gravar (aprende o ruido)\n"
                        + "# fale a 15-20cm, sem cobrir os microfones\n"
                        + "# limite: 5 min por gravacao",
                12, Color.parseColor("#8A9A8B"), false);
        tipText.setGravity(Gravity.LEFT);
        tip.addView(tipText);
        root.addView(tip, matchWrap(18));

        TextView footer = text("$ versao 1.1 // galaxy-m55 // sem-ia sem-internet",
                12, Color.parseColor("#5F7A63"), false);
        footer.setGravity(Gravity.LEFT);
        footer.setPadding(0, dp(16), 0, 0);
        root.addView(footer, matchWrap(0));

        refreshChips();
        updateActionButtons();
        return scroll;
    }

    private void refreshChips() {
        for (int i = 0; i < modeButtons.length; i++) {
            boolean sel = i == captureMode;
            modeButtons[i].setBackground(termBox(
                    sel ? Color.parseColor("#33FF66") : Color.parseColor("#050805"),
                    sel ? Color.parseColor("#33FF66") : Color.parseColor("#2E5B34")));
            modeButtons[i].setTextColor(sel ? Color.BLACK
                    : Color.parseColor("#8A9A8B"));
        }
        for (int i = 0; i < intensityButtons.length; i++) {
            boolean sel = i == intensity;
            intensityButtons[i].setBackground(termBox(
                    sel ? Color.parseColor("#33FF66") : Color.parseColor("#050805"),
                    sel ? Color.parseColor("#33FF66") : Color.parseColor("#2E5B34")));
            intensityButtons[i].setTextColor(sel ? Color.BLACK
                    : Color.parseColor("#8A9A8B"));
        }
    }

    private void updateActionButtons() {
        boolean ready = state == STATE_READY && cleanFile != null
                && cleanFile.exists();
        playOriginalButton.setEnabled(ready);
        playCleanButton.setEnabled(ready);
        shareButton.setEnabled(ready);
        saveButton.setEnabled(ready);
        float alpha = ready ? 1f : 0.45f;
        playOriginalButton.setAlpha(alpha);
        playCleanButton.setAlpha(alpha);
        shareButton.setAlpha(alpha);
        saveButton.setAlpha(alpha);
    }

    private String formatTime(double seconds) {
        int s = (int) seconds;
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    // =====================================================================
    //  Gravação
    // =====================================================================
    private void startWithPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startRecording();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startRecording();
            } else {
                Toast.makeText(this,
                        "Preciso da permissão do microfone para gravar.",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private File recordingsDir() {
        File dir = new File(getFilesDir(), "gravacoes");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void startRecording() {
        releasePlayer();
        savedToMusic = false;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        originalFile = new File(recordingsDir(), "original-" + stamp + ".wav");
        cleanFile = new File(recordingsDir(), "limpo-" + stamp + ".wav");
        state = STATE_RECORDING;
        recording = true;
        recordedSamples = 0;
        currentLevel = 0f;
        waveView.showLive();
        infoLabel.setText("");
        statusLabel.setText("[calibrando] aprendendo o ruido... silencio");
        statusLabel.setTextColor(Color.parseColor("#FFB000"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateActionButtons();
        new Thread(new Runnable() {
            @Override public void run() { recordLoop(); }
        }, "estudio-gravacao").start();
    }

    private void recordLoop() {
        AudioRecord recorder = null;
        NoiseSuppressor suppressor = null;
        StudioCleaner.WavWriter writer = null;
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            int source;
            String sourceName;
            boolean unprocessedSupported = false;
            if (Build.VERSION.SDK_INT >= 24) {
                String prop = am.getProperty(
                        AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED);
                unprocessedSupported = "true".equals(prop);
            }
            if (captureMode == 1 && unprocessedSupported) {
                source = MediaRecorder.AudioSource.UNPROCESSED;
                sourceName = "voz-pura (sem processamento)";
            } else {
                source = MediaRecorder.AudioSource.VOICE_RECOGNITION;
                sourceName = captureMode == 1
                        ? "voz-pura (reconhecimento)"
                        : "reconhecimento de voz";
            }
            int minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) throw new IllegalStateException("sem buffer");
            recorder = new AudioRecord(source, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuffer, SAMPLE_RATE / 2));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("microfone indisponível");
            }
            boolean suppressorOn = false;
            if (captureMode == 0 && NoiseSuppressor.isAvailable()) {
                try {
                    suppressor = NoiseSuppressor.create(
                            recorder.getAudioSessionId());
                    if (suppressor != null) {
                        suppressor.setEnabled(true);
                        suppressorOn = suppressor.getEnabled();
                    }
                } catch (Exception ignored) { }
            }
            captureInfo = "# captura: " + sourceName
                    + (suppressorOn ? " + redutor do galaxy" : "")
                    + " // wav 48khz";
            writer = new StudioCleaner.WavWriter(originalFile, SAMPLE_RATE);
            short[] buffer = new short[4096];
            recorder.startRecording();
            while (recording) {
                int n = recorder.read(buffer, 0, buffer.length);
                if (n <= 0) continue;
                double sum = 0;
                for (int i = 0; i < n; i++) {
                    float s = buffer[i] / 32768f;
                    writer.write(s);
                    sum += (double) s * s;
                }
                recordedSamples += n;
                currentLevel = Math.min(1f,
                        (float) Math.sqrt(sum / n) * 7f);
                if (recordedSamples >= (long) SAMPLE_RATE * MAX_SECONDS) {
                    recording = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this,
                                    "Limite de 5 minutos atingido. Limpando…",
                                    Toast.LENGTH_LONG).show();
                            stopRecordingAndClean();
                        }
                    });
                    break;
                }
            }
        } catch (final Exception e) {
            recording = false;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    state = STATE_IDLE;
                    statusLabel.setText("[erro] nao consegui gravar neste aparelho");
                    statusLabel.setTextColor(Color.parseColor("#FF5555"));
                    recordButton.setRecording(false);
                    recordButton.invalidate();
                    getWindow().clearFlags(
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        } finally {
            try { if (recorder != null) { recorder.stop(); recorder.release(); } }
            catch (Exception ignored) { }
            try { if (suppressor != null) suppressor.release(); }
            catch (Exception ignored) { }
            try { if (writer != null) writer.close(); }
            catch (Exception ignored) { }
        }
    }

    private void stopRecordingAndClean() {
        if (state != STATE_RECORDING) return;
        recording = false;
        recordButton.setRecording(false);
        recordButton.invalidate();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Espera o arquivo fechar antes de limpar.
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(350); } catch (InterruptedException ignored) { }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (recordedSamples < SAMPLE_RATE * 3L) {
                            state = STATE_IDLE;
                            statusLabel.setText(
                                    "[erro] gravacao muito curta; grave alguns segundos");
                            statusLabel.setTextColor(Color.parseColor("#FF5555"));
                            updateActionButtons();
                        } else {
                            cleanRecording();
                        }
                    }
                });
            }
        }).start();
    }

    // =====================================================================
    //  Limpeza
    // =====================================================================
    private void cleanRecording() {
        releasePlayer();
        savedToMusic = false;
        state = STATE_PROCESSING;
        statusLabel.setText("[limpando] [--------------] 0%");
        statusLabel.setTextColor(Color.parseColor("#FFB000"));
        updateActionButtons();
        final int chosenIntensity = intensity;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    StudioCleaner.Stats stats = new StudioCleaner().clean(
                            originalFile, cleanFile, chosenIntensity,
                            new StudioCleaner.Progress() {
                                @Override public void onProgress(final int percent) {
                                    runOnUiThread(new Runnable() {
                                        @Override public void run() {
                                            if (state == STATE_PROCESSING) {
                                                int filled = percent * 14 / 100;
                                                StringBuilder bar = new StringBuilder();
                                                for (int i = 0; i < 14; i++) {
                                                    bar.append(i < filled ? '#' : '-');
                                                }
                                                statusLabel.setText("[limpando] ["
                                                        + bar + "] " + percent + "%");
                                            }
                                        }
                                    });
                                }
                            });
                    final StudioCleaner.Stats done = stats;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            state = STATE_READY;
                            statusLabel.setText("[ok] pronto. compare original x limpo");
                            statusLabel.setTextColor(Color.parseColor("#33FF66"));
                            timerLabel.setText(formatTime(done.cleanedSeconds));
                            waveView.showWaveform(done.waveformPeaks);
                            String reduction = done.noiseReductionDb >= 1
                                    ? String.format(Locale.US,
                                            " // ruido -%.0f db",
                                            done.noiseReductionDb)
                                    : "";
                            infoLabel.setText(captureInfo + reduction
                                    + "\n# original " + formatTime(done.durationSeconds)
                                    + " -> limpo " + formatTime(done.cleanedSeconds)
                                    + " (silencios cortados)");
                            updateActionButtons();
                            updatePlayButtons();
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            state = STATE_IDLE;
                            statusLabel.setText("[erro] algo deu errado na limpeza; tente de novo");
                            statusLabel.setTextColor(Color.parseColor("#FF5555"));
                            updateActionButtons();
                        }
                    });
                }
            }
        }, "estudio-limpeza").start();
    }

    // =====================================================================
    //  Reprodução antes/depois
    // =====================================================================
    private void togglePlay(File file) {
        if (file == null || !file.exists()) return;
        try {
            if (player != null && file.equals(playingFile)) {
                if (player.isPlaying()) player.pause();
                else player.start();
                updatePlayButtons();
                return;
            }
            releasePlayer();
            player = new MediaPlayer();
            player.setDataSource(file.getAbsolutePath());
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mp) {
                    playSeek.setMax(Math.max(1, mp.getDuration()));
                    playSeek.setProgress(0);
                    mp.start();
                    updatePlayButtons();
                }
            });
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) {
                    playSeek.setProgress(0);
                    updatePlayButtons();
                }
            });
            playingFile = file;
            player.prepareAsync();
        } catch (Exception e) {
            Toast.makeText(this, "Não consegui tocar este áudio.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void updatePlayButtons() {
        boolean playingOriginal = player != null && player.isPlaying()
                && originalFile != null && originalFile.equals(playingFile);
        boolean playingClean = player != null && player.isPlaying()
                && cleanFile != null && cleanFile.equals(playingFile);
        playOriginalButton.setText(playingOriginal ? "|| original" : "> original");
        playCleanButton.setText(playingClean ? "|| limpo" : "> limpo");
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
            player = null;
            playingFile = null;
        }
    }

    // =====================================================================
    //  Compartilhar e salvar
    // =====================================================================
    private void shareClean() {
        if (cleanFile == null || !cleanFile.exists()) return;
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("audio/wav");
        intent.putExtra(Intent.EXTRA_STREAM,
                ShareProvider.uriFor(cleanFile.getName()));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Compartilhar áudio limpo"));
    }

    private void saveToMusic() {
        if (cleanFile == null || !cleanFile.exists()) return;
        if (savedToMusic) {
            Toast.makeText(this, "Já está salvo na pasta Música/EstudioMagico.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this,
                    "Neste Android, use Compartilhar para guardar o arquivo.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                try {
                    ContentResolver resolver = getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Audio.Media.DISPLAY_NAME,
                            cleanFile.getName());
                    values.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
                    values.put(MediaStore.Audio.Media.RELATIVE_PATH,
                            "Music/EstudioMagico");
                    values.put(MediaStore.Audio.Media.IS_PENDING, 1);
                    Uri uri = resolver.insert(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                    if (uri != null) {
                        InputStream in = new FileInputStream(cleanFile);
                        OutputStream out = resolver.openOutputStream(uri);
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        in.close();
                        out.close();
                        values.clear();
                        values.put(MediaStore.Audio.Media.IS_PENDING, 0);
                        resolver.update(uri, values, null, null);
                        ok = true;
                    }
                } catch (Exception ignored) { }
                final boolean success = ok;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (success) {
                            savedToMusic = true;
                            Toast.makeText(MainActivity.this,
                                    "Salvo em Música/EstudioMagico 🎵",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "Não consegui salvar. Use Compartilhar.",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }).start();
    }

    // =====================================================================
    //  Botão de gravar e visualizador
    // =====================================================================
    private class RecordButtonView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean recording = false;

        RecordButtonView() { super(MainActivity.this); }
        void setRecording(boolean recording) { this.recording = recording; }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            // caixa do terminal
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(null);
            paint.setColor(Color.parseColor("#050805"));
            RectF box = new RectF(dp(2), dp(2), w - dp(2), h - dp(2));
            canvas.drawRoundRect(box, dp(4), dp(4), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(recording ? Color.parseColor("#FF5555")
                    : Color.parseColor("#2E5B34"));
            canvas.drawRoundRect(box, dp(4), dp(4), paint);
            // ponto de gravação
            paint.setStyle(Paint.Style.FILL);
            boolean blink = !recording
                    || (System.currentTimeMillis() / 600) % 2 == 0;
            paint.setColor(blink ? Color.parseColor("#FF3333")
                    : Color.parseColor("#5B1F1F"));
            canvas.drawCircle(cx - dp(86), cy, dp(11), paint);
            // comando
            paint.setColor(recording ? Color.parseColor("#FF5555")
                    : Color.parseColor("#33FF66"));
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setTextSize(dp(22));
            paint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            canvas.drawText(recording ? "> parar_" : "> gravar_",
                    cx - dp(62), cy + dp(8), paint);
        }
    }

    private class WaveView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] bars = new float[42];
        private final float[] seeds = new float[42];
        private float level = 0f;
        private float[] waveform = null;
        private final int[] colors = {
                Color.parseColor("#FFB000"), Color.parseColor("#F9A8D4"),
                Color.parseColor("#C4B5FD"), Color.parseColor("#93C5FD"),
                Color.parseColor("#33FF66")};

        WaveView() {
            super(MainActivity.this);
            Random rnd = new Random(11);
            for (int i = 0; i < seeds.length; i++) {
                seeds[i] = 0.45f + rnd.nextFloat() * 0.55f;
            }
        }

        void showLive() { waveform = null; }
        void setLiveLevel(float level) { this.level = level; invalidate(); }
        void showWaveform(float[] peaks) { waveform = peaks; invalidate(); }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            if (waveform != null) {
                int count = waveform.length;
                float slot = w / count;
                float barW = slot * 0.58f;
                float max = 0.01f;
                for (float p : waveform) max = Math.max(max, p);
                for (int i = 0; i < count; i++) {
                    float bh = Math.max(dp(6), waveform[i] / max * h * 0.92f);
                    float x = i * slot + (slot - barW) / 2f;
                    float y = (h - bh) / 2f;
                    paint.setColor(colors[i % colors.length]);
                    canvas.drawRoundRect(new RectF(x, y, x + barW, y + bh),
                            barW / 2, barW / 2, paint);
                }
                return;
            }
            long now = System.currentTimeMillis();
            float slot = w / bars.length;
            float barW = slot * 0.58f;
            for (int i = 0; i < bars.length; i++) {
                float idle = 0.08f + 0.04f * (float) Math.sin(now / 450.0 + i * 0.5);
                float target = Math.max(idle, level * seeds[i]);
                bars[i] += (target - bars[i]) * 0.5f;
                float bh = Math.max(dp(7), bars[i] * h);
                float x = i * slot + (slot - barW) / 2f;
                float y = (h - bh) / 2f;
                paint.setColor(colors[i % colors.length]);
                canvas.drawRoundRect(new RectF(x, y, x + barW, y + bh),
                        barW / 2, barW / 2, paint);
            }
        }
    }
}
