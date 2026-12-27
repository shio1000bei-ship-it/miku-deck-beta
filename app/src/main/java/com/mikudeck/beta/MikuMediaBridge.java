package com.mikudeck.beta;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MikuMediaBridge {

    public interface Listener {
        void onMediaStateChanged(JSONObject stateJson);
    }

    private static final String DEFAULT_BG_HEX = "#243438";

    private final Context context;
    private final Listener listener;
    private final MediaSessionManager sessionManager;
    private final AudioManager audioManager;
    private final ComponentName listenerComponent;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();

    private final Map<String, String> uriColorCache = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 64;
        }
    };
    private final Set<String> inflightUris = new HashSet<>();

    private MediaController activeController;
    private boolean started = false;
    private String lastTrackKey = "";
    private String lastArtKey = "";
    private String cachedBgHex = DEFAULT_BG_HEX;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    bindBestController(controllers);
                }
            };

    private final MediaController.Callback controllerCallback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            emitCurrentState();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            emitCurrentState();
        }

        @Override
        public void onSessionDestroyed() {
            detachController();
            refreshActiveSessions();
        }
    };

    public MikuMediaBridge(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.sessionManager = (MediaSessionManager) this.context.getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        this.listenerComponent = new ComponentName(this.context, MikuNotificationListener.class);
    }

    public void start() {
        if (sessionManager == null) return;
        try {
            if (!started) {
                sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, mainHandler);
                started = true;
            }
            refreshActiveSessions();
        } catch (SecurityException ignored) {
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        if (sessionManager != null && started) {
            try {
                sessionManager.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Exception ignored) {
            }
            started = false;
        }
        detachController();
    }

    private void refreshActiveSessions() {
        if (sessionManager == null) return;
        try {
            List<MediaController> controllers = sessionManager.getActiveSessions(listenerComponent);
            bindBestController(controllers);
        } catch (SecurityException ignored) {
        } catch (Exception ignored) {
        }
    }

    private MediaController pickBestController(List<MediaController> controllers) {
        if (controllers == null || controllers.isEmpty()) return null;
        // 1. Currently playing app always wins
        for (MediaController c : controllers) {
            PlaybackState ps = c.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                return c;
            }
        }
        // 2. Buffering / connecting app
        for (MediaController c : controllers) {
            PlaybackState ps = c.getPlaybackState();
            if (ps != null && (ps.getState() == PlaybackState.STATE_BUFFERING
                    || ps.getState() == PlaybackState.STATE_CONNECTING)) {
                return c;
            }
        }
        // 3. Keep currently bound controller if still alive with metadata
        if (activeController != null) {
            for (MediaController c : controllers) {
                if (c.equals(activeController) && c.getMetadata() != null) {
                    return c;
                }
            }
        }
        // 4. First paused session that actually has track metadata
        for (MediaController c : controllers) {
            if (c.getMetadata() != null) {
                return c;
            }
        }
        return controllers.get(0);
    }

    private void attachControllerIfChanged(MediaController best) {
        if (activeController != best) {
            detachController();
            activeController = best;
            if (activeController != null) {
                try {
                    activeController.registerCallback(controllerCallback, mainHandler);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void bindBestController(List<MediaController> controllers) {
        attachControllerIfChanged(pickBestController(controllers));
        emitCurrentState();
    }

    public void syncActiveSessionAndEmit() {
        if (sessionManager != null) {
            try {
                List<MediaController> controllers = sessionManager.getActiveSessions(listenerComponent);
                attachControllerIfChanged(pickBestController(controllers));
            } catch (SecurityException ignored) {
            } catch (Exception ignored) {
            }
        }
        emitCurrentState();
    }

    private void detachController() {
        if (activeController != null) {
            try {
                activeController.unregisterCallback(controllerCallback);
            } catch (Exception ignored) {
            }
            activeController = null;
        }
    }

    private String computeArtFingerprint(Bitmap art) {
        if (art == null || art.isRecycled()) return "0";
        int w = art.getWidth();
        int h = art.getHeight();
        if (w <= 0 || h <= 0) return "0";
        try {
            int p1 = art.getPixel(w / 2, h / 2);
            int p2 = art.getPixel(w / 4, h / 4);
            int p3 = art.getPixel((w * 3) / 4, (h * 3) / 4);
            int p4 = art.getPixel(w / 4, (h * 3) / 4);
            int p5 = art.getPixel((w * 3) / 4, h / 4);
            return w + "x" + h + ":" + p1 + ":" + p2 + ":" + p3 + ":" + p4 + ":" + p5;
        } catch (Exception ignored) {
            return w + "x" + h;
        }
    }

    private String pickFirstNonEmptyUri(MediaMetadata meta) {
        if (meta == null) return "";
        String[] keys = new String[]{
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI
        };
        for (String k : keys) {
            String s = meta.getString(k);
            if (s != null && !s.trim().isEmpty()) {
                return s.trim();
            }
        }
        return "";
    }

    private void fetchColorFromUriAsync(final String uriStr, final String expectedTrackKey) {
        if (uriStr == null || uriStr.isEmpty()) return;
        synchronized (uriColorCache) {
            if (uriColorCache.containsKey(uriStr) || inflightUris.contains(uriStr)) {
                return;
            }
            inflightUris.add(uriStr);
        }

        artExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String extracted = null;
                Bitmap bmp = null;
                try {
                    bmp = loadDownsampledBitmapFromUri(uriStr);
                    if (bmp != null) {
                        extracted = extractDominantHex(bmp);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (bmp != null && !bmp.isRecycled()) {
                        bmp.recycle();
                    }
                    synchronized (uriColorCache) {
                        inflightUris.remove(uriStr);
                        if (extracted != null) {
                            uriColorCache.put(uriStr, extracted);
                        }
                    }
                }

                if (extracted != null) {
                    final String hexResult = extracted;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (expectedTrackKey.equals(lastTrackKey)) {
                                lastArtKey = expectedTrackKey + "|uri|" + uriStr;
                                cachedBgHex = hexResult;
                                emitCurrentState();
                            }
                        }
                    });
                }
            }
        });
    }

    private Bitmap loadDownsampledBitmapFromUri(String uriStr) {
        try {
            if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) {
                Uri uri = Uri.parse(uriStr);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                InputStream is1 = null;
                try {
                    is1 = context.getContentResolver().openInputStream(uri);
                    if (is1 != null) BitmapFactory.decodeStream(is1, null, opts);
                } finally {
                    if (is1 != null) try { is1.close(); } catch (Exception ignored) {}
                }
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;

                opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, 96);
                opts.inJustDecodeBounds = false;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                InputStream is2 = null;
                try {
                    is2 = context.getContentResolver().openInputStream(uri);
                    if (is2 != null) return BitmapFactory.decodeStream(is2, null, opts);
                } finally {
                    if (is2 != null) try { is2.close(); } catch (Exception ignored) {}
                }
            } else if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                HttpURLConnection conn = null;
                InputStream is = null;
                try {
                    URL url = new URL(uriStr);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(3000);
                    conn.setReadTimeout(4000);
                    conn.setInstanceFollowRedirects(true);
                    if (conn.getResponseCode() != 200) return null;
                    is = conn.getInputStream();
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int r;
                    while ((r = is.read(buf)) != -1 && total < 2 * 1024 * 1024) {
                        baos.write(buf, 0, r);
                        total += r;
                    }
                    byte[] data = baos.toByteArray();
                    if (data.length == 0) return null;

                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;

                    opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, 96);
                    opts.inJustDecodeBounds = false;
                    opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                } finally {
                    if (is != null) try { is.close(); } catch (Exception ignored) {}
                    if (conn != null) conn.disconnect();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private int computeInSampleSize(int width, int height, int reqSize) {
        int sample = 1;
        int minDim = Math.min(width, height);
        while ((minDim / (sample * 2)) >= reqSize) {
            sample *= 2;
        }
        return sample;
    }

    public void emitCurrentState() {
        if (listener == null) return;
        try {
            JSONObject json = new JSONObject();
            if (activeController == null) {
                json.put("hasSession", false);
                listener.onMediaStateChanged(json);
                return;
            }

            MediaMetadata meta = activeController.getMetadata();
            PlaybackState ps = activeController.getPlaybackState();

            String pkg = activeController.getPackageName() != null ? activeController.getPackageName() : "";
            String title = "";
            String artist = "";
            long durationMs = 0L;
            Bitmap art = null;
            String artUri = "";

            if (meta != null) {
                CharSequence t = meta.getText(MediaMetadata.METADATA_KEY_TITLE);
                if (t == null) t = meta.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                if (t != null) title = t.toString().trim();

                CharSequence a = meta.getText(MediaMetadata.METADATA_KEY_ARTIST);
                if (a == null) a = meta.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                if (a == null) a = meta.getText(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
                if (a != null) artist = a.toString().trim();

                durationMs = Math.max(0L, meta.getLong(MediaMetadata.METADATA_KEY_DURATION));

                art = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) art = meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (art == null) art = meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                artUri = pickFirstNonEmptyUri(meta);
            }

            boolean isPlaying = false;
            long positionMs = 0L;
            if (ps != null) {
                int st = ps.getState();
                isPlaying = (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING);
                positionMs = Math.max(0L, ps.getPosition());
                if (st == PlaybackState.STATE_PLAYING && ps.getLastPositionUpdateTime() > 0) {
                    long delta = SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime();
                    float speed = ps.getPlaybackSpeed();
                    if (speed <= 0f) speed = 1.0f;
                    positionMs += (long) (delta * speed);
                }
                if (durationMs > 0 && positionMs > durationMs) {
                    positionMs = durationMs;
                }
            }

            // Reset cached background color when track changes so missing artwork never inherits previous song's color
            String trackKey = pkg + "|" + title + "|" + artist;
            if (!trackKey.equals(lastTrackKey)) {
                lastTrackKey = trackKey;
                lastArtKey = "";
                cachedBgHex = DEFAULT_BG_HEX;
            }

            if (art != null && !art.isRecycled()) {
                String artKey = trackKey + "|bmp|" + computeArtFingerprint(art);
                if (!artKey.equals(lastArtKey)) {
                    lastArtKey = artKey;
                    cachedBgHex = extractDominantHex(art);
                }
            } else if (!artUri.isEmpty()) {
                String cachedUriHex;
                synchronized (uriColorCache) {
                    cachedUriHex = uriColorCache.get(artUri);
                }
                if (cachedUriHex != null) {
                    lastArtKey = trackKey + "|uri|" + artUri;
                    cachedBgHex = cachedUriHex;
                } else {
                    fetchColorFromUriAsync(artUri, trackKey);
                }
            }

            json.put("hasSession", true);
            json.put("packageName", pkg);
            json.put("title", title);
            json.put("artist", artist);
            json.put("isPlaying", isPlaying);
            json.put("positionMs", positionMs);
            json.put("durationMs", durationMs);
            json.put("bgHex", cachedBgHex);

            listener.onMediaStateChanged(json);
        } catch (Exception ignored) {
        }
    }

    public void playPause() {
        if (activeController != null) {
            try {
                PlaybackState ps = activeController.getPlaybackState();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    activeController.getTransportControls().pause();
                } else {
                    activeController.getTransportControls().play();
                }
                return;
            } catch (Exception ignored) {
            }
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
    }

    public void next() {
        if (activeController != null) {
            try {
                activeController.getTransportControls().skipToNext();
                return;
            } catch (Exception ignored) {
            }
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public void previous() {
        if (activeController != null) {
            try {
                activeController.getTransportControls().skipToPrevious();
                return;
            } catch (Exception ignored) {
            }
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    public void seekTo(long posMs) {
        if (activeController == null) {
            refreshActiveSessions();
        }
        if (activeController != null) {
            try {
                activeController.getTransportControls().seekTo(Math.max(0L, posMs));
            } catch (Exception ignored) {
            }
        }
    }

    private void dispatchMediaKey(int keyCode) {
        if (audioManager == null) return;
        try {
            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        } catch (Exception ignored) {
        }
    }

    private static class ColorBucket {
        double weightSum;
        double rSum;
        double gSum;
        double bSum;
        int count;
    }

    private boolean isLetterboxPixel(int argb, float[] hsv) {
        int a = (argb >>> 24) & 0xFF;
        if (a < 180) return true;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        Color.RGBToHSV(r, g, b, hsv);
        float s = hsv[1];
        float v = hsv[2];
        return (v < 0.12f && s < 0.20f) || (v > 0.93f && s < 0.08f);
    }

    private boolean isRowLetterbox(int[] pixels, int w, int y, float[] hsv) {
        int barCount = 0;
        int rowOff = y * w;
        for (int x = 0; x < w; x++) {
            if (isLetterboxPixel(pixels[rowOff + x], hsv)) {
                barCount++;
            }
        }
        return barCount >= (int) (w * 0.88f);
    }

    private boolean isColLetterbox(int[] pixels, int w, int x, int y0, int y1, float[] hsv) {
        int barCount = 0;
        int span = Math.max(1, y1 - y0);
        for (int y = y0; y < y1; y++) {
            if (isLetterboxPixel(pixels[y * w + x], hsv)) {
                barCount++;
            }
        }
        return barCount >= (int) (span * 0.88f);
    }

    private String extractDominantHex(Bitmap src) {
        try {
            final int size = 48;
            Bitmap small = Bitmap.createScaledBitmap(src, size, size, true);
            int w = small.getWidth();
            int h = small.getHeight();
            int[] pixels = new int[w * h];
            small.getPixels(pixels, 0, w, 0, 0, w, h);
            if (small != src) small.recycle();

            float[] hsv = new float[3];

            // 1. Trim solid black/white letterbox or pillarbox bars (e.g. 16:9 YouTube thumbnails)
            int top = 0;
            int bottom = h;
            int maxTrimY = (int) (h * 0.30f);
            while (top < maxTrimY && isRowLetterbox(pixels, w, top, hsv)) top++;
            while (bottom > h - maxTrimY && isRowLetterbox(pixels, w, bottom - 1, hsv)) bottom--;
            if (bottom - top < 12) {
                top = 0;
                bottom = h;
            }

            int left = 0;
            int right = w;
            int maxTrimX = (int) (w * 0.30f);
            while (left < maxTrimX && isColLetterbox(pixels, w, left, top, bottom, hsv)) left++;
            while (right > w - maxTrimX && isColLetterbox(pixels, w, right - 1, top, bottom, hsv)) right--;
            if (right - left < 12) {
                left = 0;
                right = w;
            }

            // 2. Trim outer 8% margin to avoid thin album jacket frames
            int mx = Math.max(1, (int) ((right - left) * 0.08f));
            int my = Math.max(1, (int) ((bottom - top) * 0.08f));
            if ((right - left) > mx * 2 + 8) {
                left += mx;
                right -= mx;
            }
            if ((bottom - top) > my * 2 + 8) {
                top += my;
                bottom -= my;
            }

            double cx = (left + right - 1) * 0.5;
            double cy = (top + bottom - 1) * 0.5;
            double rx = Math.max(1.0, (right - left) * 0.5);
            double ry = Math.max(1.0, (bottom - top) * 0.5);

            Map<Integer, ColorBucket> chromaBuckets = new HashMap<>();
            Map<Integer, ColorBucket> neutralBuckets = new HashMap<>();
            int activeCount = 0;
            int chromaCount = 0;

            for (int y = top; y < bottom; y++) {
                int rowOff = y * w;
                for (int x = left; x < right; x++) {
                    int c = pixels[rowOff + x];
                    int a = (c >>> 24) & 0xFF;
                    if (a < 180) continue;

                    int r = (c >>> 16) & 0xFF;
                    int g = (c >>> 8) & 0xFF;
                    int b = c & 0xFF;
                    activeCount++;

                    Color.RGBToHSV(r, g, b, hsv);
                    float s = hsv[1];
                    float v = hsv[2];

                    // Center-weighted spatial importance (corners ~0.75, center 1.25)
                    double nx = (x - cx) / rx;
                    double ny = (y - cy) / ry;
                    double dist = Math.min(1.4142, Math.hypot(nx, ny));
                    double centerW = 1.25 - 0.50 * (dist / 1.4142);

                    // Fine 16-step RGB bucket for faithful color fidelity
                    int key = ((r / 16) << 10) | ((g / 16) << 5) | (b / 16);

                    // Neutral fallback pool (used only for genuinely monochrome/grayscale artwork)
                    double nw = centerW;
                    if (v < 0.07f || v > 0.96f) {
                        nw *= 0.35;
                    }
                    ColorBucket nb = neutralBuckets.get(key);
                    if (nb == null) {
                        nb = new ColorBucket();
                        neutralBuckets.put(key, nb);
                    }
                    nb.weightSum += nw;
                    nb.rSum += r * nw;
                    nb.gSum += g * nw;
                    nb.bSum += b * nw;
                    nb.count++;

                    // Chromatic pool: exclude near-black, near-white, and dull grey
                    if (s >= 0.15f && v >= 0.11f && !(v > 0.94f && s < 0.18f)) {
                        chromaCount++;
                        double vW;
                        if (v < 0.22f) {
                            vW = 0.45 + 0.55 * (v / 0.22);
                        } else if (v > 0.85f) {
                            vW = 0.55 + 0.45 * ((1.0 - v) / 0.15);
                        } else {
                            vW = 1.0;
                        }
                        double sW = 0.35 + 1.55 * Math.pow(s, 1.25);
                        double cw = centerW * sW * vW;

                        ColorBucket cb = chromaBuckets.get(key);
                        if (cb == null) {
                            cb = new ColorBucket();
                            chromaBuckets.put(key, cb);
                        }
                        cb.weightSum += cw;
                        cb.rSum += r * cw;
                        cb.gSum += g * cw;
                        cb.bSum += b * cw;
                        cb.count++;
                    }
                }
            }

            ColorBucket winner = null;
            if (activeCount > 0 && chromaCount >= Math.max(8, (int) (activeCount * 0.07f)) && !chromaBuckets.isEmpty()) {
                double bestScore = -1.0;
                for (ColorBucket b : chromaBuckets.values()) {
                    double score = b.weightSum * Math.pow(Math.max(1, b.count), 0.15);
                    if (score > bestScore) {
                        bestScore = score;
                        winner = b;
                    }
                }
            }

            if (winner == null && !neutralBuckets.isEmpty()) {
                double bestScore = -1.0;
                for (ColorBucket b : neutralBuckets.values()) {
                    double score = b.weightSum * Math.pow(Math.max(1, b.count), 0.10);
                    if (score > bestScore) {
                        bestScore = score;
                        winner = b;
                    }
                }
            }

            if (winner == null || winner.weightSum <= 0.0) {
                return DEFAULT_BG_HEX;
            }

            int wr = (int) Math.min(255, Math.max(0, Math.round(winner.rSum / winner.weightSum)));
            int wg = (int) Math.min(255, Math.max(0, Math.round(winner.gSum / winner.weightSum)));
            int wb = (int) Math.min(255, Math.max(0, Math.round(winner.bSum / winner.weightSum)));

            // 3. Refine HSV to avoid pitch-black crush or blinding neon while faithfully preserving hue/mood
            Color.RGBToHSV(wr, wg, wb, hsv);
            if (hsv[2] < 0.14f) {
                hsv[2] = 0.14f;
            } else if (hsv[2] > 0.86f) {
                hsv[2] = 0.86f;
            }
            if (hsv[1] > 0.68f && hsv[2] > 0.60f) {
                hsv[1] = 0.68f;
            }
            int refined = Color.HSVToColor(hsv);
            int rr = Color.red(refined);
            int rg = Color.green(refined);
            int rb = Color.blue(refined);
            return String.format(Locale.US, "#%02X%02X%02X", rr, rg, rb);
        } catch (Exception ignored) {
            return DEFAULT_BG_HEX;
        }
    }
}
