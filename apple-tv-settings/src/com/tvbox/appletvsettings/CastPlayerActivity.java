package com.tvbox.appletvsettings;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Full-screen DLNA playback screen (video, music, photos) in the same glassy tvOS
 * style as the AirPlay receiver and the TvBoxSettings app.
 *
 * Screens (see ui-mockup/ design files):
 *   - default idle screen: music page with placeholder cover + "等待投屏" empty state
 *   - music page: cover + NOW PLAYING meta + progress + control row
 *   - video page: fullscreen video + bottom glass control dock (auto-hides)
 * All playback/protocol logic (pendingPlay, retries, key handling) is unchanged.
 */
public class CastPlayerActivity extends Activity {

    private static CastPlayerActivity inst;
    private static volatile boolean pendingPlay = false;
    static Runnable onCompleteListener;

    private String kind = "video", uri = "", title = "", mime = "", artUri = "", artist = "", album = "";
    private SurfaceView videoSurface;
    /** Background-prepared MediaPlayer for video; SurfaceView.ONLY the player is created off the UI thread. */
    private volatile ExoPlayer videoMp;
    private ImageView imageView;
    private volatile ExoPlayer audio;
    private NowPlayingView nowView;
    private IdleView idleView;
    private VideoDockView dockView;
    private BackdropView backdrop;
    private FrameLayout root;
    private boolean idle = false;
    private int videoRetries = 0;
    /** Content generation: bumped on every teardown so stale async callbacks no-op. */
    private int gen = 0;
    private volatile boolean prepared = false;
    private volatile boolean wantPlay = false;
    /** Bumped whenever the screenshot progress watcher should stop. */
    private volatile int watchSeq = 0;
    /** True while the backdrop is showing a retry/error message (progress must not overwrite it). */
    private volatile boolean progressSuppressed = false;
    private float volume = 1f;
    private boolean muted = false;
    private Bitmap artBitmap;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Delayed jump to the idle page after Stop (cancelled when a new cast arrives right away). */
    private boolean idlePending = false;
    private final Runnable idleTask = new Runnable() {
        @Override public void run() {
            if (idlePending) { idlePending = false; enterIdle(); }
        }
    };

    static void launch(Context ctx, String uri, String title, String mime, String kind, String artUri, String artist, String album) {
        pendingPlay = false;
        Intent i = new Intent(ctx, CastPlayerActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra("uri", uri);
        i.putExtra("title", title == null ? "" : title);
        i.putExtra("mime", mime == null ? "" : mime);
        i.putExtra("kind", kind == null ? "video" : kind);
        i.putExtra("art", artUri == null ? "" : artUri);
        i.putExtra("artist", artist == null ? "" : artist);
        i.putExtra("album", album == null ? "" : album);
        ctx.startActivity(i);
    }

    static void play() {
        pendingPlay = true;
        CastPlayerActivity a = inst;
        if (a == null) return;
        a.wantPlay = true;
        a.runOnUiThread(a::doPlay);
    }

    static void pause() {
        pendingPlay = false;
        CastPlayerActivity a = inst;
        if (a == null) return;
        a.wantPlay = false;
        a.runOnUiThread(a::doPause);
    }

    static void stop() {
        CastPlayerActivity a = inst;
        if (a == null) return;
        a.runOnUiThread(a::doStop);
    }

    static void seekTo(int ms) {
        CastPlayerActivity a = inst;
        if (a == null) return;
        a.runOnUiThread(() -> a.doSeek(ms));
    }

    static int getPosition() {
        CastPlayerActivity a = inst;
        if (a == null) return 0;
        try {
            if (a.videoMp != null && a.prepared && !a.idle) return exoPos(a.videoMp);
            if (a.audio != null && a.prepared) return exoPos(a.audio);
        } catch (Throwable ignore) {}
        return 0;
    }

    static int getDuration() {
        CastPlayerActivity a = inst;
        if (a == null) return 0;
        try {
            if (a.videoMp != null && a.prepared && !a.idle) return exoDur(a.videoMp);
            if (a.audio != null && a.prepared) return exoDur(a.audio);
        } catch (Throwable ignore) {}
        return 0;
    }

    static void setVolume(float v, boolean mute) {
        CastPlayerActivity a = inst;
        if (a == null) return;
        a.volume = Math.max(0f, Math.min(1f, v));
        a.muted = mute;
        a.runOnUiThread(a::applyVolume);
    }

    static boolean isActive() { return inst != null; }
    static String getCurrentKind() { return inst == null ? "" : inst.kind; }
    static String getCurrentTitle() { return inst == null ? "" : inst.title; }

    private void applyVolume() {
        float v = muted ? 0f : volume;
        try { if (audio != null) audio.setVolume(v); } catch (Throwable ignore) {}
        try { if (videoMp != null) videoMp.setVolume(v); } catch (Throwable ignore) {}
    }

    private void cancelPendingIdle() {
        idlePending = false;
        ui.removeCallbacks(idleTask);
    }

    private void doPlay() {
        try {
            android.util.Log.d("CastPlayer", "doPlay idle=" + idle + " gen=" + gen + " uri=" + uri);
            cancelPendingIdle();
            if (idle) {
                // Phone sent Stop then Play for the same item: restore the content in place.
                if (uri == null || uri.isEmpty()) return;
                boolean wp = wantPlay;
                readIntent(getIntent());
                if (idle) return;
                buildViews();
                wantPlay = wp;
                pendingPlay = false;
            }
            if (videoMp != null && prepared && !idle && !videoMp.isPlaying()) videoMp.play();
            if (audio != null && prepared && !audio.isPlaying()) audio.play();
            if (nowView != null) nowView.resume();
        } catch (Throwable ignore) {}
    }

    private void doPause() {
        try {
            if (videoMp != null && prepared && videoMp.isPlaying()) videoMp.pause();
            if (audio != null && prepared && audio.isPlaying()) audio.pause();
            if (nowView != null) nowView.pause();
        } catch (Throwable ignore) {}
    }

    private void doStop() {
        // Casting apps send Stop immediately before the next SetAVTransportURI when skipping
        // tracks. Don't jump to the idle page right away (it would flash between tracks):
        // pause now and only fall back to the idle page if nothing new arrives within 2 s.
        cancelPendingIdle();
        try { if (videoMp != null) videoMp.setPlayWhenReady(false); } catch (Throwable ignore) {}
        try { if (audio != null && prepared) audio.pause(); } catch (Throwable ignore) {}
        if (nowView != null) nowView.pause();
        idlePending = true;
        ui.postDelayed(idleTask, 2000);
    }

    private void doSeek(int ms) {
        try {
            if (videoMp != null && prepared && !idle) videoMp.seekTo((long) ms);
            if (audio != null && prepared) audio.seekTo((long) ms);
        } catch (Throwable ignore) {}
    }

    private void toggleLocalPlayPause() {
        try {
            boolean playing;
            if (audio != null && prepared) playing = audio.isPlaying();
            else if (videoMp != null && !idle) playing = prepared && videoMp.isPlaying();
            else return;
            wantPlay = !playing;
            if (playing) doPause(); else doPlay();
        } catch (Throwable ignore) {}
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (idle) return super.onKeyDown(keyCode, event);
        boolean isCenter = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_SPACE;
        if ("audio".equals(kind) && audio != null && prepared) {
            if (isCenter) {
                toggleLocalPlayPause();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                int pos = Math.max(0, exoPos(audio) - 10000);
                audio.seekTo((long) pos);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                int dur = exoDur(audio);
                int pos = exoPos(audio) + 10000;
                if (dur > 0) pos = Math.min(dur, pos);
                audio.seekTo((long) pos);
                return true;
            }
        }
        if ("video".equals(kind) && videoMp != null) {
            if (isCenter) {
                if (dockView != null) dockView.show();
                toggleLocalPlayPause();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (dockView != null) dockView.show();
                try {
                    if (prepared) {
                        int dur = exoDur(videoMp);
                        int pos = exoPos(videoMp)
                                + (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 10000 : -10000);
                        pos = Math.max(0, dur > 0 ? Math.min(dur, pos) : pos);
                        videoMp.seekTo((long) pos);
                    }
                } catch (Throwable ignore) {}
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void playbackComplete() {
        if (nowView != null) nowView.pause();
        if (onCompleteListener != null) {
            Runnable r = onCompleteListener;
            ui.post(r);
        }
        // Playback finished → back to the default (idle) page.
        ui.post(this::enterIdle);
    }

    /** Parse cast content extras from an intent into the instance fields. */
    private void readIntent(Intent it) {
        if (it != null) {
            uri = it.getStringExtra("uri");
            title = it.getStringExtra("title");
            mime = it.getStringExtra("mime");
            kind = it.getStringExtra("kind");
            artUri = it.getStringExtra("art");
            artist = it.getStringExtra("artist");
            album = it.getStringExtra("album");
            if (uri == null) uri = "";
            if (title == null) title = "";
            if (mime == null) mime = "";
            if (kind == null) kind = "video";
            if (artUri == null) artUri = "";
            if (artist == null) artist = "";
            if (album == null) album = "";
        } else {
            uri = ""; title = ""; mime = ""; kind = "video"; artUri = ""; artist = ""; album = "";
        }
        idle = uri.isEmpty();
        if (!idle && title.isEmpty()) title = guessName(uri);
    }

    /** Release everything currently on screen (players, async loaders, views). */
    private void teardownViews() {
        gen++;
        android.util.Log.d("CastPlayer", "teardown gen->" + gen);
        prepared = false;
        wantPlay = false;
        videoRetries = 0;
        artBitmap = null;
        // Release players (ExoPlayer.release() is non-blocking and safe on the UI thread).
        final ExoPlayer oldAudio = audio;
        audio = null;
        if (oldAudio != null) {
            try { oldAudio.release(); } catch (Throwable ignore) {}
        }
        final ExoPlayer oldMp = videoMp;
        videoMp = null;
        if (oldMp != null) {
            try { oldMp.release(); } catch (Throwable ignore) {}
        }
        try { if (dockView != null) { dockView.hideNow(); } } catch (Throwable ignore) {}
        if (root != null) {
            try { root.removeAllViews(); } catch (Throwable ignore) {}
        }
        videoSurface = null;
        imageView = null;
        nowView = null;
        idleView = null;
        backdrop = null;
        dockView = null;
    }

    /** (Re)build the screen for the current content fields. Safe to call repeatedly. */
    private void buildViews() {
        if (root == null) return;
        teardownViews();
        if (idle) {
            // Default screen: music page in its empty state.
            idleView = new IdleView(this);
            root.addView(idleView, new FrameLayout.LayoutParams(-1, -1));
        } else if ("audio".equals(kind)) {
            nowView = new NowPlayingView(this);
            root.addView(nowView, new FrameLayout.LayoutParams(-1, -1));
            loadArtwork();
            setupAudio();
        } else if ("image".equals(kind)) {
            backdrop = new BackdropView(this, title, "正在加载图片…");
            root.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
            imageView = new ImageView(this);
            imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            imageView.setBackgroundColor(0xFF060A15);
            imageView.setVisibility(View.GONE);
            root.addView(imageView, new FrameLayout.LayoutParams(-1, -1));
            loadImage();
        } else {
            // SurfaceView must stay attached/visible so its SurfaceHolder is created. The
            // MediaPlayer is prepared on a worker thread (the system prepareAsync can block
            // for tens of seconds on big HTTP sources — doing it on the UI thread caused ANRs).
            // The tvOS backdrop is added after it and covers the SurfaceView while connecting/erroring.
            videoSurface = new SurfaceView(this);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
            lp.gravity = Gravity.CENTER;
            root.addView(videoSurface, lp);
            backdrop = new BackdropView(this, title, "正在连接手机媒体服务器…");
            backdrop.setVisibility(View.GONE); // only shown for errors; buffering happens on the playback page
            root.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
            dockView = new VideoDockView(this);
            root.addView(dockView, new FrameLayout.LayoutParams(-1, -1));
            setupVideo();
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        inst = this;
        if (pendingPlay) { wantPlay = true; pendingPlay = false; }
        readIntent(getIntent());

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF060A15);
        setContentView(root);

        buildViews();
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private String guessName(String u) {
        try {
            String p = Uri.parse(u).getLastPathSegment();
            if (p == null) return "未知媒体";
            int dot = p.lastIndexOf('.');
            return dot > 0 ? p.substring(0, dot) : p;
        } catch (Throwable t) { return "未知媒体"; }
    }

    /** Short format label for the video dock, e.g. "DLNA 投送 · MKV". */
    private String buildDockMeta() {
        String ext = "";
        try {
            String p = Uri.parse(uri).getPath();
            if (p != null) {
                int q = p.indexOf('?');
                if (q >= 0) p = p.substring(0, q);
                int dot = p.lastIndexOf('.');
                if (dot >= 0 && dot < p.length() - 1) ext = p.substring(dot + 1).toUpperCase(Locale.US);
            }
        } catch (Throwable ignore) {}
        if (!isRealExt(ext)) ext = "";
        if (ext.isEmpty() && mime != null && mime.contains("/")) {
            String sub = mime.substring(mime.indexOf('/') + 1);
            int semi = sub.indexOf(';');
            if (semi >= 0) sub = sub.substring(0, semi);
            ext = sub.trim().toUpperCase(Locale.US);
        }
        if (!isRealExt(ext)) ext = "";
        return ext.isEmpty() ? "DLNA 投送" : "DLNA 投送 · " + ext;
    }

    /** Format hints from phones can be wildcards like "video/*" — only show real extensions. */
    private static boolean isRealExt(String e) {
        if (e == null || e.length() < 2 || e.length() > 5) return false;
        for (int i = 0; i < e.length(); i++) {
            char ch = e.charAt(i);
            if (!((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9'))) return false;
        }
        return true;
    }

    private void loadArtwork() {
        if (artUri == null || artUri.isEmpty()) return;
        final int g = gen;
        final String src = artUri;
        new Thread(() -> {
            Bitmap bmp = null;
            HttpURLConnection c = null;
            try {
                URL u = new URL(src);
                c = (HttpURLConnection) u.openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(10000);
                c.connect();
                InputStream in = c.getInputStream();
                bmp = BitmapFactory.decodeStream(in);
                in.close();
            } catch (Throwable ignore) {
            } finally {
                try { if (c != null) c.disconnect(); } catch (Throwable ignore) {}
            }
            final Bitmap fb = bmp;
            if (fb != null) ui.post(() -> {
                if (g != gen) return; // content changed while downloading
                artBitmap = fb;
                if (nowView != null) nowView.invalidate();
            });
        }).start();
    }

    private ExoPlayer newPlayer() {
        DefaultLoadControl lc = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(2000, 8000, 500, 1000)
                .build();
        // Short timeouts: phone-cast stream endpoints (e.g. http://phone:8080/upnp.flv) can
        // accept the TCP connection and never answer — fail fast instead of hanging for ~2min.
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(2500)
                .setReadTimeoutMs(8000);
        // Phone system-cast FLV streams (http://phone:8080/upnp.flv) carry raw AAC frames
        // with no AAC Sequence Header -> media3 FlvExtractor NPE. FlvFixupDataSource inserts
        // the missing sequence header so both the mirrored video and the audio decode.
        final DefaultDataSource.Factory base = new DefaultDataSource.Factory(this, http);
        DataSource.Factory fixed = new DataSource.Factory() {
            @Override public DataSource createDataSource() {
                return new FlvFixupDataSource(base.createDataSource());
            }
        };
        return new ExoPlayer.Builder(this)
                .setLoadControl(lc)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(fixed))
                .build();
    }

    private static boolean isConnError(int code) {
        return code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS;
    }

    private static int exoPos(ExoPlayer p) {
        try { long v = p.getCurrentPosition(); return v > 0 ? (int) v : 0; } catch (Throwable t) { return 0; }
    }

    private static int exoDur(ExoPlayer p) {
        try { long d = p.getDuration(); return (d > 0 && d != C.TIME_UNSET) ? (int) d : 0; } catch (Throwable t) { return 0; }
    }

    private void setupVideo() {
        try {
            if (videoSurface == null) return;
            final int g = gen;
            android.util.Log.d("CastPlayer", "setupVideo(exo) g=" + g + " uri=" + uri);
            prepared = false;
            progressSuppressed = false;
            // No separate "connecting/buffering" backdrop page: stay on the video page and
            // let the control dock show the track while it loads. Backdrop is only used for
            // error messages now.
            if (backdrop != null) backdrop.setVisibility(View.GONE);
            if (dockView != null) dockView.show();
            final ExoPlayer p = newPlayer();
            p.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
            p.setVideoSurfaceView(videoSurface);
            p.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    android.util.Log.d("CastPlayer", "video state=" + state + " g=" + g + " pos=" + p.getCurrentPosition()
                            + " buf=" + p.getBufferedPosition() + " pwr=" + p.getPlayWhenReady() + " gen=" + gen);
                    if (g != gen) return;
                    if (state == Player.STATE_READY) {
                        if (!prepared) {
                            prepared = true;
                            videoRetries = 0;
                            if (backdrop != null) backdrop.setVisibility(View.GONE);
                            if (wantPlay) { try { p.setPlayWhenReady(true); } catch (Throwable ignore) {} }
                            if (dockView != null) dockView.show();
                        } else {
                            if (backdrop != null) backdrop.setVisibility(View.GONE);
                        }
                    } else if (state == Player.STATE_BUFFERING) {
                        if (prepared) {
                            // Keep the video page visible (no buffering page): just show the dock.
                            if (backdrop != null) backdrop.setVisibility(View.GONE);
                            if (dockView != null) dockView.show();
                        }
                    } else if (state == Player.STATE_ENDED) {
                        playbackComplete();
                    }
                }
                @Override public void onPlayerError(PlaybackException e) {
                    android.util.Log.d("CastPlayer", "video error " + e.errorCode + " g=" + g + " gen=" + gen);
                    if (g != gen) return;
                    prepared = false;
                    progressSuppressed = true;
                    final boolean connErr = isConnError(e.errorCode);
                    // Connection-type failures on phone-cast stream endpoints (e.g. upnp.flv that
                    // accepts the socket but never sends a byte) rarely recover: don't retry,
                    // show the targeted hint right away.
                    final int maxRetries = connErr ? 0 : 2;
                    if (videoRetries < maxRetries) {
                        videoRetries++;
                        if (backdrop != null) {
                            backdrop.setVisibility(View.VISIBLE);
                            backdrop.setStatus("连接中断，正在重试（" + videoRetries + "/" + maxRetries + "）…", false);
                        }
                        if (dockView != null) dockView.hideNow();
                        ui.postDelayed(() -> {
                            if (g != gen) return;
                            try { p.release(); } catch (Throwable ignore) {}
                            setupVideo();
                        }, 600);
                    } else {
                        if (backdrop != null) {
                            backdrop.setVisibility(View.VISIBLE);
                            if (connErr) {
                                backdrop.setStatus("手机投屏服务无响应", true);
                                backdrop.setDetail("手机端的投屏流没有返回数据\n请保持手机亮屏并停留在投屏界面\n或改用 App 内自带的 DLNA 投屏");
                            } else {
                                backdrop.setStatus("无法播放此视频", true);
                                backdrop.setDetail("手机媒体服务器连接失败或格式不支持\n请确认手机与电视连接同一 WiFi，并保持手机投屏界面开启");
                            }
                        }
                    }
                }
                @Override public void onVideoSizeChanged(VideoSize vs) {
                    if (g != gen) return;
                    if (vs.width > 0 && vs.height > 0) resizeVideoSurface(g, vs.width, vs.height);
                }
            });
            p.setMediaItem(MediaItem.fromUri(uri));
            p.setPlayWhenReady(wantPlay);
            videoMp = p;
            p.prepare();
        } catch (Throwable t) {
            android.util.Log.d("CastPlayer", "setupVideo(exo) failed: " + t);
            if (backdrop != null) {
                backdrop.setVisibility(View.VISIBLE);
                backdrop.setStatus("播放出错", true);
            }
        }
    }

    private void resizeVideoSurface(final int g, int vw, int vh) {
        if (g != gen || videoSurface == null || vw <= 0 || vh <= 0) return;
        android.view.ViewParent vp = videoSurface.getParent();
        if (!(vp instanceof View)) return;
        View parent = (View) vp;
        int pw = parent.getWidth(), ph = parent.getHeight();
        if (pw <= 0 || ph <= 0) return;
        float scale = Math.min(pw / (float) vw, ph / (float) vh);
        int nw = Math.round(vw * scale), nh = Math.round(vh * scale);
        if (!(videoSurface.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) videoSurface.getLayoutParams();
        if (lp.width == nw && lp.height == nh) return;
        lp.width = nw;
        lp.height = nh;
        lp.gravity = Gravity.CENTER;
        videoSurface.setLayoutParams(lp);
    }

    /** Feed "正在缓冲视频 · 35%" into the backdrop while the system player downloads the source. */
    private void startProgressWatcher(final int g) {
        final String src = uri;
        if (src == null || !(src.startsWith("http://") || src.startsWith("https://"))) return;
        final int seq = ++watchSeq;
        new Thread(() -> {
            long total = 0;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(src).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("Range", "bytes=0-1");
                int code = c.getResponseCode();
                if (code == 206 || code == 200) {
                    String cr = c.getHeaderField("Content-Range");
                    if (cr != null) {
                        int slash = cr.lastIndexOf('/');
                        if (slash >= 0) {
                            try { total = Long.parseLong(cr.substring(slash + 1).trim()); } catch (Throwable ignore) {}
                        }
                    }
                    if (total <= 0) total = c.getContentLengthLong();
                }
                try { InputStream in = c.getInputStream(); in.close(); } catch (Throwable ignore) {}
                c.disconnect();
            } catch (Throwable ignore) {}
            final long totalSize = total;
            final long base = android.net.TrafficStats.getTotalRxBytes();
            if (base <= 0) return;
            while (seq == watchSeq && g == gen && !prepared) {
                try { Thread.sleep(600); } catch (InterruptedException e) { break; }
                if (seq != watchSeq || g != gen || prepared) break;
                long now = android.net.TrafficStats.getTotalRxBytes();
                long recv = now > base ? now - base : 0;
                if (totalSize > 0 && recv > totalSize) recv = totalSize;
                int pct = -1;
                final String msg;
                if (totalSize > 0) {
                    pct = (int) Math.min(99, recv * 100 / totalSize);
                    msg = String.format(Locale.US, "正在缓冲视频 · %d%%（%.0f / %.0f MB）", pct, recv / 1048576.0, totalSize / 1048576.0);
                } else {
                    msg = String.format(Locale.US, "正在缓冲视频… 已接收 %.0f MB", recv / 1048576.0);
                }
                final int fpct = pct;
                ui.post(() -> {
                    if (seq != watchSeq || g != gen || prepared || progressSuppressed) return;
                    if (backdrop == null || backdrop.getVisibility() != View.VISIBLE) return;
                    backdrop.setProgress(fpct, msg);
                });
            }
        }, "cast-progress").start();
    }

    private void setupAudio() {
        try {
            final int g = gen;
            final ExoPlayer p = newPlayer();
            p.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true);
            audio = p;
            p.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    android.util.Log.d("CastPlayer", "audio state=" + state + " g=" + g + " gen=" + gen);
                    if (g != gen) return;
                    if (state == Player.STATE_READY) finishAudioPrepared(g, p);
                    else if (state == Player.STATE_ENDED) playbackComplete();
                }
                @Override public void onPlayerError(PlaybackException e) {
                    android.util.Log.d("CastPlayer", "audio error " + e.errorCode + " g=" + g + " gen=" + gen);
                    if (g != gen) return;
                    if (nowView != null) nowView.showError(isConnError(e.errorCode) ? "手机投屏服务无响应" : ("播放出错 (" + e.errorCode + ")"));
                }
            });
            p.setMediaItem(MediaItem.fromUri(uri));
            p.setPlayWhenReady(wantPlay);
            p.prepare();
        } catch (Throwable t) {
            android.util.Log.d("CastPlayer", "setupAudio(exo) failed: " + t);
            if (nowView != null) nowView.showError("无法播放此音频");
        }
    }

    /** Mark audio ready + refresh UI. Runs on the UI thread, idempotent. */
    private void finishAudioPrepared(final int g, final ExoPlayer mp) {
        if (g != gen || prepared) return;
        prepared = true;
        android.util.Log.d("CastPlayer", "audio ready g=" + g + " gen=" + gen + " wantPlay=" + wantPlay);
        applyVolume();
        if (nowView != null) nowView.setPlayer(mp, title);
        if (wantPlay) {
            try { mp.setPlayWhenReady(true); } catch (Throwable ignore) {}
            if (nowView != null) nowView.resume();
        } else if (nowView != null) {
            nowView.pause();
        }
    }

    private void loadImage() {
        if (backdrop != null) { backdrop.setVisibility(View.VISIBLE); backdrop.setStatus("正在加载图片…", false); }
        final int g = gen;
        final String src = uri;
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                URL u = new URL(src);
                HttpURLConnection c = (HttpURLConnection) u.openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                c.connect();
                InputStream in = c.getInputStream();
                bmp = BitmapFactory.decodeStream(in);
                in.close();
            } catch (Throwable ignore) {}
            final Bitmap fb = bmp;
            runOnUiThread(() -> {
                if (g != gen) return; // content changed while loading
                if (imageView != null) {
                    if (fb != null) {
                        imageView.setImageBitmap(fb);
                        imageView.setVisibility(View.VISIBLE);
                        if (backdrop != null) backdrop.setVisibility(View.GONE);
                    } else {
                        if (backdrop != null) {
                            backdrop.setVisibility(View.VISIBLE);
                            backdrop.setStatus("无法加载图片", true);
                            backdrop.setDetail("无法连接手机媒体服务器\n请确认手机与电视连接同一 WiFi，并保持手机投屏界面开启");
                        }
                    }
                }
            });
        }).start();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null || root == null) return;
        android.util.Log.d("CastPlayer", "onNewIntent uri=" + (intent == null ? null : intent.getStringExtra("uri")) + " pendingPlay=" + pendingPlay);
        // The cast screen may live in a task behind another app's task (e.g. the AirPlay
        // receiver UI) after being launched from the background service — bring it forward.
        bringTaskToFront();
        cancelPendingIdle();
        setIntent(intent);
        // New cast content while this screen is already open → rebuild in place.
        // (The old finish()+startActivity() approach stacked multiple instances
        //  and later intents could clobber the content that just arrived.)
        readIntent(intent);
        buildViews();
        wantPlay = pendingPlay;
        pendingPlay = false;
    }

    private void bringTaskToFront() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) am.moveTaskToFront(getTaskId(), 0);
        } catch (Throwable ignore) {}
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        gen++; // stop any queued async callbacks from touching this instance
        ui.removeCallbacks(idleTask);
        // If we go away while media was active, tell the DLNA stack playback ended so
        // the settings page / phone don't stay stuck on "playing".
        boolean wasActive = prepared && (audio != null || (videoMp != null && !idle));
        final ExoPlayer vmAudio = audio;
        audio = null;
        if (vmAudio != null) {
            try { vmAudio.release(); } catch (Throwable ignore) {}
        }
        final ExoPlayer vm = videoMp;
        videoMp = null;
        if (vm != null) {
            try { vm.release(); } catch (Throwable ignore) {}
        }
        if (wasActive && onCompleteListener != null) {
            try { onCompleteListener.run(); } catch (Throwable ignore) {}
        }
        if (inst == this) inst = null;
    }

    /** Tear down current playback and return to the default idle (music empty-state) page. */
    private void enterIdle() {
        if (idle) return;
        teardownViews();
        idle = true;
        if (root != null) {
            idleView = new IdleView(this);
            root.addView(idleView, new FrameLayout.LayoutParams(-1, -1));
        }
    }

    // ================= shared drawing helpers (design units = 1280x720, scaled by u) =================

    static final int C_CYAN = 0xFF5AC8FA;
    static final int C_VIOLET = 0xFF7C5CFF;
    static final int C_GREEN = 0xFF30D158;
    static final int C_TEXT = 0xFFF5F7FB;
    static final int C_SUB = 0xFF8FA0BF;
    static final int C_DIM = 0xFF9AA7BD;

    /** Scale a color's alpha by f (0..1), keeping RGB. */
    static int dimc(int color, float f) {
        int a = Math.round(((color >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, f)));
        return (a << 24) | (color & 0xFFFFFF);
    }

    void drawBackground(Canvas c, float w, float h) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, 0, 0, h, new int[]{0xFF060A15, 0xFF0D1730, 0xFF0A1020}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new RadialGradient(w * 0.80f, h * 0.12f, w * 0.45f, new int[]{0x333B82F6, 0x00000000}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new RadialGradient(w * 0.10f, h * 0.92f, w * 0.42f, new int[]{0x2230D158, 0x00000000}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
    }

    /** Glass panel: translucent white fill + light stroke. */
    void drawGlass(Canvas c, RectF r, float radius, float u, float alpha) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        // layered fill: slight vertical gradient like the mockups
        p.setShader(new LinearGradient(r.left, r.top, r.left, r.bottom,
                new int[]{dimc(0xFFFFFFFF, 0.115f * alpha), dimc(0xFFFFFFFF, 0.05f * alpha)}, null, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, radius, radius, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1f, 1.2f * u));
        p.setColor(dimc(0xFFFFFFFF, 0.17f * alpha));
        c.drawRoundRect(r, radius, radius, p);
    }

    /** Rounded pill button (glass or gradient main) with icon glyph drawn by drawIcon(). */
    void drawBtn(Canvas c, float cx, float cy, float size, float u, boolean main, boolean focus, float alpha, int icon) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        RectF r = new RectF(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f);
        float rad = size / 2f;
        if (main) {
            float glowR = size * 1.35f;
            p.setStyle(Paint.Style.FILL);
            p.setShader(new RadialGradient(cx, cy, glowR, new int[]{dimc(0x5AC8FA, 0.32f * alpha), dimc(0x5AC8FA, 0f)}, null, Shader.TileMode.CLAMP));
            c.drawCircle(cx, cy, glowR, p);
            p.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom, new int[]{dimc(C_CYAN, alpha), dimc(C_VIOLET, alpha)}, null, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.3f * u));
            p.setColor(dimc(0xFFFFFFFF, 0.40f * alpha));
            c.drawRoundRect(r, rad, rad, p);
        } else {
            p.setStyle(Paint.Style.FILL);
            p.setColor(dimc(0xFFFFFFFF, 0.10f * alpha));
            c.drawRoundRect(r, rad, rad, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.2f * alpha * u));
            p.setColor(dimc(0xFFFFFFFF, 0.16f * alpha));
            c.drawRoundRect(r, rad, rad, p);
        }
        if (focus) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, 2f * u));
            p.setColor(dimc(C_CYAN, alpha));
            float g = 5f * u;
            c.drawRoundRect(r.left - g, r.top - g, r.right + g, r.bottom + g, rad + g, rad + g, p);
        }
        drawIcon(c, icon, cx, cy, size * 0.36f, main ? 0xFFFFFFFF : dimc(0xFFFFFFFF, 0.92f * alpha), p);
    }

    /** Icon glyphs inside round buttons. */
    void drawIcon(Canvas c, int icon, float cx, float cy, float s, int color, Paint p) {
        p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
        Path path = new Path();
        switch (icon) {
            case 0: // play
                path.moveTo(cx - s * 0.55f, cy - s * 0.95f);
                path.lineTo(cx + s * 0.85f, cy);
                path.lineTo(cx - s * 0.55f, cy + s * 0.95f);
                path.close();
                c.drawPath(path, p);
                break;
            case 1: // pause
                c.drawRoundRect(cx - s * 0.75f, cy - s * 0.95f, cx - s * 0.15f, cy + s * 0.95f, s * 0.14f, s * 0.14f, p);
                c.drawRoundRect(cx + s * 0.15f, cy - s * 0.95f, cx + s * 0.75f, cy + s * 0.95f, s * 0.14f, s * 0.14f, p);
                break;
            case 2: { // prev
                float bw = Math.max(2f, s * 0.22f);
                c.drawRoundRect(cx - s * 0.95f, cy - s * 0.85f, cx - s * 0.95f + bw, cy + s * 0.85f, bw / 2f, bw / 2f, p);
                path.moveTo(cx + s * 0.15f, cy - s * 0.95f);
                path.lineTo(cx - s * 0.65f, cy);
                path.lineTo(cx + s * 0.15f, cy + s * 0.95f);
                path.close();
                c.drawPath(path, p);
                break;
            }
            case 3: { // next
                float bw = Math.max(2f, s * 0.22f);
                c.drawRoundRect(cx + s * 0.95f - bw, cy - s * 0.85f, cx + s * 0.95f, cy + s * 0.85f, bw / 2f, bw / 2f, p);
                path.moveTo(cx - s * 0.15f, cy - s * 0.95f);
                path.lineTo(cx + s * 0.65f, cy);
                path.lineTo(cx - s * 0.15f, cy + s * 0.95f);
                path.close();
                c.drawPath(path, p);
                break;
            }
            case 4: { // menu (3 lines)
                float halfW = s * 0.95f, th = Math.max(2f, s * 0.20f);
                for (int i = -1; i <= 1; i++) {
                    c.drawRoundRect(cx - halfW, cy + i * s * 0.55f - th / 2f, cx + halfW, cy + i * s * 0.55f + th / 2f, th / 2f, th / 2f, p);
                }
                break;
            }
            case 5: { // fullscreen corners
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(2f, s * 0.22f));
                p.setStrokeCap(Paint.Cap.ROUND);
                float a = s * 0.95f, b = s * 0.45f;
                Path cr = new Path();
                cr.moveTo(cx - a, cy - a + b); cr.lineTo(cx - a, cy - a); cr.lineTo(cx - a + b, cy - a);
                cr.moveTo(cx + a - b, cy - a); cr.lineTo(cx + a, cy - a); cr.lineTo(cx + a, cy - a + b);
                cr.moveTo(cx + a, cy + a - b); cr.lineTo(cx + a, cy + a); cr.lineTo(cx + a - b, cy + a);
                cr.moveTo(cx - a + b, cy + a); cr.lineTo(cx - a, cy + a); cr.lineTo(cx - a, cy + a - b);
                c.drawPath(cr, p);
                break;
            }
        }
    }

    /**
     * Bottom key-hint bar (centered): optional plain prefix + [key chip, description] segments.
     * segs = {"OK", "播放 / 暂停"} etc.
     */
    void drawKeyHint(Canvas c, float w, float h, float u, String prefix, String[][] segs) {
        Paint cap = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        float font = 15f * u;
        cap.setTextSize(font);
        cap.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cap.setColor(0xD9FFFFFF);
        txt.setTextSize(font);
        txt.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        txt.setColor(0x6BFFFFFF);

        float chipPad = 10f * u, chipH = 26f * u, gapSeg = 24f * u, gapCapTxt = 9f * u, gapPrefix = 16f * u;
        float total = 0;
        if (prefix != null && !prefix.isEmpty()) total += txt.measureText(prefix) + gapPrefix;
        for (String[] s : segs) total += cap.measureText(s[0]) + chipPad * 2 + gapCapTxt + txt.measureText(s[1]) + gapSeg;
        total -= gapSeg;

        float x = w / 2f - total / 2f;
        float chipCy = h - 30f * u - chipH / 2f;
        float baseline = chipCy + font * 0.36f;

        if (prefix != null && !prefix.isEmpty()) {
            c.drawText(prefix, x, baseline, txt);
            x += txt.measureText(prefix) + gapPrefix;
        }
        for (String[] s : segs) {
            float cw = cap.measureText(s[0]) + chipPad * 2;
            RectF r = new RectF(x, chipCy - chipH / 2f, x + cw, chipCy + chipH / 2f);
            cap.setStyle(Paint.Style.FILL);
            cap.setColor(0x1AFFFFFF);
            c.drawRoundRect(r, 7f * u, 7f * u, cap);
            cap.setStyle(Paint.Style.STROKE);
            cap.setStrokeWidth(Math.max(1f, 1f * u));
            cap.setColor(0x2EFFFFFF);
            c.drawRoundRect(r, 7f * u, 7f * u, cap);
            cap.setStyle(Paint.Style.FILL);
            cap.setTextAlign(Paint.Align.LEFT);
            c.drawText(s[0], x + chipPad, baseline, cap);
            x += cw + gapCapTxt;
            c.drawText(s[1], x, baseline, txt);
            x += txt.measureText(s[1]) + gapSeg;
        }
    }

    /** Round control-button row used by the music + idle pages. */
    void drawControlRow(Canvas c, float x, float cy, float u, boolean playing, float alpha, boolean focusMenu) {
        float[] sizes = {56f, 74f, 92f, 74f, 56f};
        float gap = 22f;
        float cur = x;
        for (int i = 0; i < sizes.length; i++) {
            float size = sizes[i] * u;
            float cx = cur + size / 2f;
            boolean main = i == 2;
            int icon;
            if (i == 0) icon = 2;          // prev
            else if (i == 1) icon = 0;     // play
            else if (i == 2) icon = playing ? 1 : 0; // main: pause while playing
            else if (i == 3) icon = 3;     // next
            else icon = 4;                 // menu
            if (i == 1 || i == 3) {
                // secondary play/next are dimmer glass, icon smaller
                drawBtn(c, cx, cy, size, u, false, false, alpha * 0.9f, icon);
            } else {
                drawBtn(c, cx, cy, size, u, main, i == 4 && focusMenu, alpha, icon);
            }
            cur += size + gap * u;
        }
    }

    static String fmt(int ms) {
        if (ms <= 0) return "00:00";
        int s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    static String fmtH(int ms) {
        if (ms <= 0) return "00:00";
        int s = ms / 1000;
        if (s >= 3600) return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    int countFit(String text, Paint paint, float maxW) {
        float wsum = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int n = Character.charCount(cp);
            String ch = text.substring(i, i + n);
            float cw = paint.measureText(ch);
            if (wsum + cw > maxW) break;
            wsum += cw;
            i += n;
        }
        return i;
    }

    String ellipsize(String text, Paint paint, float maxW) {
        String ell = "…";
        float ew = paint.measureText(ell);
        int n = countFit(text, paint, Math.max(0, maxW - ew));
        return text.substring(0, n).trim() + ell;
    }

    /** Draw text shrinking font size until it fits maxW (minSize in design units). */
    void drawFitText(Canvas c, String text, float x, float baseline, float maxW, float size, float u, int color, Paint tp) {
        float s = size;
        tp.setTextSize(s * u);
        tp.setColor(color);
        while (s > 12f && tp.measureText(text) > maxW) {
            s -= 1f;
            tp.setTextSize(s * u);
        }
        c.drawText(text, x, baseline, tp);
    }

    Shader artShader(Bitmap bmp, RectF dst) {
        BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix m = new Matrix();
        float bw = bmp.getWidth(), bh = bmp.getHeight();
        float dw = dst.width(), dh = dst.height();
        float s = Math.max(dw / bw, dh / bh);
        m.setScale(s, s);
        m.postTranslate(dst.left + (dw - bw * s) / 2f, dst.top + (dh - bh * s) / 2f);
        shader.setLocalMatrix(m);
        return shader;
    }

    /** tvOS-style loading / error screen for DLNA video and photos (never leaves the TV black). */
    class BackdropView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        final String trackTitle;
        String status;
        String detail = "";
        boolean error = false;
        int progress = -1; // 0..99 while buffering a cast video, -1 = hide the bar
        final long animStart = System.currentTimeMillis();

        BackdropView(Context c, String title, String status) {
            super(c);
            this.trackTitle = title == null ? "" : title;
            this.status = status;
        }

        void setStatus(String s, boolean isError) {
            status = s; error = isError; if (!isError) detail = "";
            progress = -1;
            invalidate();
        }

        void setProgress(int pct, String s) {
            if (s != null) status = s;
            progress = pct;
            invalidate();
        }

        void setDetail(String d) { detail = d == null ? "" : d; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float sc = Math.min(w / 1920f, h / 1080f);
            if (sc <= 0) return;
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(255);
            p.setShader(new LinearGradient(0, 0, 0, h, new int[]{0xFF060A15, 0xFF0D1730, 0xFF0A1020}, null, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(new RadialGradient(w * 0.78f, h * 0.16f, w * 0.42f, new int[]{0x333B82F6, 0x00000000}, null, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(new RadialGradient(w * 0.12f, h * 0.9f, w * 0.4f, new int[]{0x2230D158, 0x00000000}, null, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);

            double phase = (System.currentTimeMillis() - animStart) / 1000.0;
            float pulse = (float) (Math.sin(phase * 2.2) * 0.5 + 0.5);
            float cx = w / 2f, iconCy = h * 0.39f;

            // breathing glow behind the glass card (cyan while loading, red on error)
            float haloR = (150f + pulse * 14f) * sc;
            p.setShader(new RadialGradient(cx, iconCy, haloR, new int[]{error ? 0x4DFF3D5F : 0x553B82F6, 0x00000000}, null, Shader.TileMode.CLAMP));
            c.drawCircle(cx, iconCy, haloR, p);
            p.setShader(null);

            // glass card in the same style as the cover on the idle/music pages
            float card = 150f * sc;
            RectF rf = new RectF(cx - card / 2f, iconCy - card / 2f, cx + card / 2f, iconCy + card / 2f);
            p.setShader(new LinearGradient(rf.left, rf.top, rf.left, rf.bottom,
                    new int[]{0x1FFFFFFF, 0x0DFFFFFF}, null, Shader.TileMode.CLAMP));
            c.drawRoundRect(rf, 34f * sc, 34f * sc, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.4f * sc));
            p.setColor(0x38FFFFFF);
            c.drawRoundRect(rf, 34f * sc, 34f * sc, p);
            p.setStyle(Paint.Style.FILL);

            // glyph: play triangle while loading, amber "!" on error
            if (error) {
                tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
                tp.setTextSize(74f * sc);
                tp.setColor(0xFFFFB84D);
                tp.setTextAlign(Paint.Align.CENTER);
                c.drawText("!", cx, iconCy + 26f * sc, tp);
            } else {
                Path tri = new Path();
                tri.moveTo(cx - 22f * sc, iconCy - 34f * sc);
                tri.lineTo(cx + 38f * sc, iconCy);
                tri.lineTo(cx - 22f * sc, iconCy + 34f * sc);
                tri.close();
                p.setColor(0xE6FFFFFF);
                c.drawPath(tri, p);
            }

            // title
            tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tp.setTextSize(44f * sc);
            tp.setColor(0xFFF5F7FB);
            tp.setTextAlign(Paint.Align.CENTER);
            String t = trackTitle;
            if (t.length() > 36) t = t.substring(0, 35) + "…";
            c.drawText(t, cx, h * 0.60f, tp);

            // status
            tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tp.setTextSize(22f * sc);
            tp.setColor(error ? 0xFFFFB84D : 0xFFB9C1D2);
            c.drawText(status, cx, h * 0.68f, tp);

            // buffering progress bar (only while a cast video is downloading)
            if (!error && progress >= 0) {
                p.setAlpha(255);
                p.setShader(null);
                p.setStyle(Paint.Style.FILL);
                float bw = 320f * sc, bh = 6f * sc;
                float bx = cx - bw / 2f, by = h * 0.735f;
                p.setColor(0x26FFFFFF);
                c.drawRoundRect(new RectF(bx, by, bx + bw, by + bh), bh / 2f, bh / 2f, p);
                float fw = bw * Math.max(0f, Math.min(1f, progress / 100f));
                if (fw > 0) {
                    p.setShader(new LinearGradient(bx, by, bx + bw, by, new int[]{0xFF5AC8FA, 0xFF7C5CFF}, null, Shader.TileMode.CLAMP));
                    c.drawRoundRect(new RectF(bx, by, bx + fw, by + bh), bh / 2f, bh / 2f, p);
                    p.setShader(null);
                }
            }

            if (detail != null && !detail.isEmpty()) {
                tp.setTextSize(18f * sc);
                tp.setColor(0xFF9AA7BD);
                String[] lines = detail.split("\n");
                float y = h * 0.75f;
                for (String ln : lines) { c.drawText(ln, cx, y, tp); y += 30f * sc; }
            }

            if (!error) {
                // animated loading dots
                p.setColor(0xFF60A5FA);
                for (int i = 0; i < 3; i++) {
                    float a = (float) (0.35 + 0.65 * Math.abs(Math.sin(phase * 3.0 - i * 0.7)));
                    p.setAlpha((int) (255 * a));
                    c.drawCircle(cx + (i - 1) * 22f * sc, h * 0.855f, 6f * sc, p);
                }
                p.setAlpha(255);
                postInvalidateOnAnimation();
            }
        }
    }

    /**
     * Music playing screen (design: ui-mockup/02-dlna-music.html).
     * Cover left, NOW PLAYING meta + source pill + progress + control row right,
     * centered key hints at the bottom.
     */
    class NowPlayingView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();
        ExoPlayer mp;
        String trackTitle;
        String status = "正在准备…";
        long animStart = System.currentTimeMillis();
        boolean playing = false;
        boolean error = false;

        NowPlayingView(Context c) { super(c); }

        void setPlayer(ExoPlayer m, String t) {
            mp = m; trackTitle = t; playing = true; error = false; status = "正在准备…";
            animStart = System.currentTimeMillis();
            invalidate();
        }
        void resume() { playing = true; invalidate(); }
        void pause() { playing = false; invalidate(); }
        void showError(String s) { status = s; error = true; playing = false; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float u = w / 1280f;
            if (u <= 0) return;
            drawBackground(c, w, h);

            double phase = (System.currentTimeMillis() - animStart) / 1000.0;
            float pulse = (float) (Math.sin(phase * 2.2) * 0.5 + 0.5);

            // ----- layout (design px): content block centered vertically -----
            String titleStr = trackTitle == null || trackTitle.isEmpty() ? title : trackTitle;
            if (titleStr == null) titleStr = "";
            tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tp.setTextSize(56f * u);
            int titleLines = 1;
            if (countFit(titleStr, tp, 620f * u) < titleStr.length()) titleLines = 2;
            boolean fullUi = mp != null && !error;

            float colL, y0;
            float artSize = 360f * u;
            float contentW = artSize + 64f * u + 620f * u;
            float left = Math.max(44f * u, (w - contentW) / 2f);
            float artCx = left + artSize / 2f, artCy = h / 2f;
            colL = left + artSize + 64f * u;

            float total;
            if (fullUi) {
                // label 40 + title lines*64 + (14+34) subtitle + (22+34) pill + (40+8+12+20) progress + (36+92) ctrls
                total = 40f + titleLines * 64f + 48f + 56f + 80f + 128f;
            } else {
                total = 40f + titleLines * 64f + 48f;
            }
            y0 = h / 2f - total * u / 2f;

            // ----- left: album artwork card with pulsing halo -----
            float radius = 32f * u;
            float haloR = (225f + pulse * 18f) * u;
            p.setShader(new RadialGradient(artCx, artCy, haloR,
                    new int[]{0x553B82F6, 0x2230D158, 0x0030D158}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(artCx, artCy, haloR, p);
            p.setShader(null);

            rect.set(artCx - artSize / 2f, artCy - artSize / 2f, artCx + artSize / 2f, artCy + artSize / 2f);
            p.setStyle(Paint.Style.FILL);
            if (artBitmap != null) {
                p.setShader(artShader(artBitmap, rect));
                c.drawRoundRect(rect, radius, radius, p);
                p.setShader(null);
            } else {
                p.setShader(new LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                        new int[]{0xFF2A3550, 0xFF121828}, null, Shader.TileMode.CLAMP));
                c.drawRoundRect(rect, radius, radius, p);
                p.setShader(null);
                tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
                tp.setTextSize(132f * u);
                tp.setColor(0x66FFFFFF);
                tp.setTextAlign(Paint.Align.CENTER);
                c.drawText("♪", artCx, artCy + 46f * u, tp);
                tp.setTextAlign(Paint.Align.LEFT);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.5f * u));
            p.setColor(0x30FFFFFF);
            c.drawRoundRect(rect, radius, radius, p);
            p.setStyle(Paint.Style.FILL);

            // ----- right: info column -----
            float colW = 620f * u;
            float y = y0;

            // NOW PLAYING label with animated equalizer bars
            tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            tp.setTextSize(17f * u);
            tp.setLetterSpacing(0.16f);
            tp.setColor(C_CYAN);
            tp.setTextAlign(Paint.Align.LEFT);
            float labelBaseline = y + 16f * u;
            float bx = colL;
            if (playing && !error) {
                p.setColor(C_CYAN);
                float barBottom = labelBaseline + 4f * u;
                for (int i = 0; i < 4; i++) {
                    float bh = (8f + (float) Math.abs(Math.sin(phase * 4.4 + i * 0.9)) * 12f) * u;
                    float bl = bx + i * 6f * u;
                    c.drawRoundRect(bl, barBottom - bh, bl + 4f * u, barBottom, 2f * u, 2f * u, p);
                }
            }
            bx += 4f * 6f * u + 12f * u;
            c.drawText(error ? "DLNA 音乐" : "NOW PLAYING", bx, labelBaseline, tp);
            tp.setLetterSpacing(0f);
            y += 40f * u;

            // title (up to 2 lines, ellipsized)
            tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tp.setTextSize(56f * u);
            tp.setColor(C_TEXT);
            tp.setTextAlign(Paint.Align.LEFT);
            String rest = titleStr;
            float titleY = y + 50f * u;
            float lineH = 64f * u;
            for (int line = 0; line < 2 && !rest.isEmpty(); line++) {
                String draw;
                int count = countFit(rest, tp, colW);
                if (count >= rest.length()) {
                    draw = rest;
                    rest = "";
                } else if (line == 1) {
                    draw = ellipsize(rest, tp, colW);
                    rest = "";
                } else {
                    draw = rest.substring(0, Math.max(1, count));
                    rest = rest.substring(Math.max(1, count)).trim();
                }
                c.drawText(draw, colL, titleY, tp);
                titleY += lineH;
            }
            y += titleLines * 64f * u;

            if (fullUi) {
                // subtitle: artist · album (falls back to a generic line)
                String sub;
                if (artist != null && !artist.isEmpty()) {
                    sub = artist + ((album != null && !album.isEmpty()) ? " · " + album : "");
                } else {
                    sub = "DLNA 无线音乐推送";
                }
                tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
                tp.setTextSize(26f * u);
                tp.setColor(0xADFFFFFF);
                y += 14f * u;
                drawFitText(c, sub, colL, y + 26f * u, colW, 26f, u, 0xADFFFFFF, tp);
                y += 34f * u;

                // source pill: ♪ DLNA 无线投送 · 音乐
                String pillText = "♪  DLNA 无线投送 · 音乐";
                tp.setTextSize(15f * u);
                tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                float pillW = tp.measureText(pillText) + 40f * u;
                float pillTop = y + 22f * u;
                RectF pr = new RectF(colL, pillTop, colL + pillW, pillTop + 34f * u);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x14FFFFFF);
                c.drawRoundRect(pr, 17f * u, 17f * u, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1f, 1f * u));
                p.setColor(0x21FFFFFF);
                c.drawRoundRect(pr, 17f * u, 17f * u, p);
                p.setStyle(Paint.Style.FILL);
                tp.setColor(0xB8FFFFFF);
                c.drawText(pillText, colL + 20f * u, pillTop + 23f * u, tp);
                y += 56f * u;

                // progress
                float barY = y + 40f * u;
                int pos = 0, dur = 0;
                try { pos = exoPos(mp); dur = exoDur(mp); } catch (Throwable ignore) {}
                p.setColor(0x29FFFFFF);
                c.drawRoundRect(colL, barY, colL + colW, barY + 8f * u, 4f * u, 4f * u, p);
                float frac = dur > 0 ? Math.min(1f, Math.max(0f, (float) pos / dur)) : 0f;
                float pw = Math.max(8f * u, colW * frac);
                p.setShader(new LinearGradient(colL, 0, colL + colW, 0, C_CYAN, C_VIOLET, Shader.TileMode.CLAMP));
                c.drawRoundRect(colL, barY, colL + pw, barY + 8f * u, 4f * u, 4f * u, p);
                p.setShader(null);
                if (dur > 0) {
                    p.setColor(0xFFFFFFFF);
                    c.drawCircle(colL + pw, barY + 4f * u, 9f * u, p);
                }
                tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
                tp.setTextSize(17f * u);
                tp.setColor(0x99FFFFFF);
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText(fmt(pos), colL, barY + 8f * u + 12f * u + 16f * u, tp);
                tp.setTextAlign(Paint.Align.RIGHT);
                c.drawText(dur > 0 ? "−" + fmt(dur - pos) : "−00:00", colL + colW, barY + 8f * u + 12f * u + 16f * u, tp);
                tp.setTextAlign(Paint.Align.LEFT);
                y = barY + 8f * u + 12f * u + 20f * u;

                // control row
                drawControlRow(c, colL, y + 36f * u + 46f * u, u, playing, 1f, true);
            } else {
                // preparing / error: status line instead of meta
                tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
                tp.setTextSize(22f * u);
                tp.setColor(error ? 0xFFFFB84D : C_DIM);
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText(status, colL, y + 30f * u, tp);
            }

            // bottom centered key hints
            drawKeyHint(c, w, h, u, "", new String[][]{
                    {"OK", "播放 / 暂停"},
                    {"← →", "快退 / 快进"},
                    {"返回", "退出"}
            });

            if (playing || mp == null) postInvalidateOnAnimation();
        }
    }

    /**
     * Default screen: music page in its empty state (design: ui-mockup/01-music-idle.html).
     * Shown when the receiver opens with nothing cast yet and after playback ends.
     */
    class IdleView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();
        final long animStart = System.currentTimeMillis();
        boolean running = false;
        String devName = "Play";

        IdleView(Context c) {
            super(c);
            refreshStatus();
        }

        /** Cheap status lookup (no per-frame prefs reads). */
        void refreshStatus() {
            try {
                DlnaServer s = DlnaServer.get();
                if (s != null) {
                    running = s.isRunning();
                    String fn = s.getFriendlyName();
                    if (fn != null && !fn.isEmpty()) devName = fn;
                } else {
                    String n = getContext().getSharedPreferences("settings", Context.MODE_PRIVATE).getString("dlna_name", "");
                    if (!n.isEmpty()) devName = n;
                }
            } catch (Throwable ignore) {}
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            refreshStatus();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float u = w / 1280f;
            if (u <= 0) return;
            drawBackground(c, w, h);

            double phase = (System.currentTimeMillis() - animStart) / 1000.0;
            float pulse = (float) (Math.sin(phase * 2.2) * 0.5 + 0.5);

            // ----- left: glass placeholder cover with breathing glow -----
            float artSize = 360f * u;
            float contentW = artSize + 64f * u + 620f * u;
            float left = Math.max(44f * u, (w - contentW) / 2f);
            float artCx = left + artSize / 2f, artCy = h / 2f;
            float colL = left + artSize + 64f * u;
            float colW = 620f * u;
            float radius = 32f * u;

            // breathing cyan glow behind the cover
            float glowR = (110f + pulse * 34f) * u;
            p.setShader(new RadialGradient(artCx, artCy, glowR, new int[]{dimc(C_CYAN, 0.40f), dimc(C_CYAN, 0f)}, null, Shader.TileMode.CLAMP));
            c.drawCircle(artCx, artCy, glowR, p);
            p.setShader(null);

            rect.set(artCx - artSize / 2f, artCy - artSize / 2f, artCx + artSize / 2f, artCy + artSize / 2f);
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                    new int[]{dimc(0xFFFFFFFF, 0.11f), dimc(0xFFFFFFFF, 0.04f)}, null, Shader.TileMode.CLAMP));
            c.drawRoundRect(rect, radius, radius, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.4f * u));
            p.setColor(0x33FFFFFF);
            c.drawRoundRect(rect, radius, radius, p);
            p.setStyle(Paint.Style.FILL);

            // double music note icon (vector, no font dependency)
            drawNoteIcon(c, artCx, artCy, u, 0xCCFFFFFF);

            // ----- right: status / title / description / pill / dimmed controls -----
            float total = 40f + 64f + 86f + 56f + 80f + 128f;
            float y = h / 2f - total * u / 2f;

            // status line
            float statusBaseline = y + 16f * u;
            p.setStyle(Paint.Style.FILL);
            if (running) {
                p.setColor(C_GREEN);
                c.drawCircle(colL + 5f * u, statusBaseline - 5f * u, 5f * u, p);
                tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                tp.setTextSize(17f * u);
                tp.setColor(C_GREEN);
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText("接收运行中 · 设备「" + devName + "」", colL + 20f * u, statusBaseline, tp);
            } else {
                p.setColor(0x66FFFFFF);
                c.drawCircle(colL + 5f * u, statusBaseline - 5f * u, 5f * u, p);
                tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                tp.setTextSize(17f * u);
                tp.setColor(C_DIM);
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText("DLNA 接收已关闭 · 请在设置中开启", colL + 20f * u, statusBaseline, tp);
            }
            y += 40f * u;

            // headline: 等待 + gradient 投屏
            tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tp.setTextSize(56f * u);
            tp.setLetterSpacing(-0.02f);
            tp.setTextAlign(Paint.Align.LEFT);
            String head1 = "等待", head2 = "投屏";
            tp.setColor(C_TEXT);
            c.drawText(head1, colL, y + 50f * u, tp);
            float w1 = tp.measureText(head1);
            float w2 = tp.measureText(head2);
            tp.setShader(new LinearGradient(colL + w1, 0, colL + w1 + w2, 0, C_CYAN, C_VIOLET, Shader.TileMode.CLAMP));
            c.drawText(head2, colL + w1, y + 50f * u, tp);
            tp.setShader(null);
            tp.setLetterSpacing(0f);
            y += 64f * u;

            // two description lines
            tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tp.setTextAlign(Paint.Align.LEFT);
            y += 14f * u;
            drawFitText(c, "打开手机上的音乐、视频或相册，选择「" + devName + "」即可上屏",
                    colL, y + 22f * u, colW, 24f, u, 0x9EFFFFFF, tp);
            drawFitText(c, "iPhone 也可从控制中心镜像或投送音频",
                    colL, y + 22f * u + 36f * u, colW, 24f, u, 0x9EFFFFFF, tp);
            y += 72f * u;

            // support pill
            String pillText = "♪  支持音乐 · 视频 · 图片 · 屏幕镜像";
            tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            tp.setTextSize(15f * u);
            float pillW = tp.measureText(pillText) + 40f * u;
            float pillTop = y + 22f * u;
            RectF pr = new RectF(colL, pillTop, colL + pillW, pillTop + 34f * u);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x14FFFFFF);
            c.drawRoundRect(pr, 17f * u, 17f * u, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1f * u));
            p.setColor(0x21FFFFFF);
            c.drawRoundRect(pr, 17f * u, 17f * u, p);
            p.setStyle(Paint.Style.FILL);
            tp.setColor(0xA6FFFFFF);
            c.drawText(pillText, colL + 20f * u, pillTop + 23f * u, tp);
            y += 56f * u;

            // dimmed progress + times
            float barY = y + 40f * u;
            p.setColor(0x14FFFFFF);
            c.drawRoundRect(colL, barY, colL + colW, barY + 8f * u, 4f * u, 4f * u, p);
            tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tp.setTextSize(17f * u);
            tp.setColor(0x33FFFFFF);
            tp.setTextAlign(Paint.Align.LEFT);
            c.drawText("00:00", colL, barY + 8f * u + 12f * u + 16f * u, tp);
            tp.setTextAlign(Paint.Align.RIGHT);
            c.drawText("00:00", colL + colW, barY + 8f * u + 12f * u + 16f * u, tp);
            tp.setTextAlign(Paint.Align.LEFT);
            y = barY + 8f * u + 12f * u + 20f * u;

            // dimmed control row (decorative)
            drawControlRow(c, colL, y + 36f * u + 46f * u, u, false, 0.38f, false);

            // bottom hint
            drawKeyHint(c, w, h, u, "手机投屏后自动开始播放　", new String[][]{{"返回", "退出"}});

            postInvalidateOnAnimation();
        }

        /** Vector double-eighth-note glyph (avoids font glyph dependency). */
        void drawNoteIcon(Canvas c, float cx, float cy, float u, int color) {
            Paint np = new Paint(Paint.ANTI_ALIAS_FLAG);
            np.setColor(color);
            float headR = 15f * u;
            float topY = cy - 52f * u;
            float h1x = cx - 32f * u, h1y = cy + 46f * u;
            float h2x = cx + 12f * u, h2y = cy + 26f * u;
            float stem1 = h1x + headR - 2f * u;
            float stem2 = h2x + headR - 2f * u;
            // beam
            np.setStyle(Paint.Style.STROKE);
            np.setStrokeWidth(9f * u);
            np.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(stem1, topY, stem2, topY, np);
            // stems
            np.setStrokeWidth(7f * u);
            c.drawLine(stem1, h1y - 4f * u, stem1, topY, np);
            c.drawLine(stem2, h2y - 4f * u, stem2, topY, np);
            // heads
            np.setStyle(Paint.Style.FILL);
            c.drawCircle(h1x, h1y, headR, np);
            c.drawCircle(h2x, h2y, headR, np);
        }
    }

    /**
     * Bottom glass control dock for video playback (design: ui-mockup/03-dlna-video.html).
     * Auto-hides a few seconds after the last key press while playing.
     */
    class VideoDockView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean visible = false;
        long hideAt = 0;
        final String meta;

        VideoDockView(Context c) {
            super(c);
            meta = buildDockMeta();
            setVisibility(GONE);
        }

        void show() {
            if (backdrop != null && backdrop.getVisibility() == View.VISIBLE) return;
            hideAt = System.currentTimeMillis() + 6000;
            if (!visible) {
                visible = true;
                setVisibility(View.VISIBLE);
                setAlpha(0f);
                animate().alpha(1f).setDuration(220).start();
            }
            invalidate();
        }

        void hideNow() {
            visible = false;
            animate().cancel();
            setAlpha(0f);
            setVisibility(GONE);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float u = w / 1280f;
            if (u <= 0) return;

            if (visible && System.currentTimeMillis() > hideAt && videoMp != null && prepared && videoMp.isPlaying()) {
                visible = false;
                animate().alpha(0f).setDuration(300).withEndAction(() -> setVisibility(GONE)).start();
            }

            float padX = 30f * u, padY = 22f * u;
            float L = 44f * u, R = w - 44f * u;
            float dockH = padY + 24f * u + 12f * u + 7f * u + 10f * u + 20f * u + padY;
            float dockTop = h - 84f * u - dockH;
            RectF dock = new RectF(L, dockTop, R, dockTop + dockH);
            drawGlass(c, dock, 26f * u, u, 1f);
            // darken slightly for legibility over video
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x660A0E1A);
            c.drawRoundRect(dock, 26f * u, 26f * u, p);

            float innerL = L + padX;
            float titleBaseline = dockTop + padY + 17f * u;

            // buttons on the right: next / main / menu / fullscreen
            float[] sizes = {60f, 76f, 60f, 60f};
            float gap = 26f * u;
            float btnTotal = 0;
            for (float s : sizes) btnTotal += s * u;
            btnTotal += gap * (sizes.length - 1);
            float btnsL = R - padX - btnTotal;
            float barRight = btnsL - gap;
            float barL = innerL;

            // title + meta
            tp.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            tp.setTextSize(18f * u);
            tp.setColor(0xF2F5FBFF);
            tp.setTextAlign(Paint.Align.LEFT);
            String t = title == null ? "" : title;
            float maxTitleW = barRight - innerL - 260f * u;
            if (tp.measureText(t) > maxTitleW) t = ellipsize(t, tp, maxTitleW);
            c.drawText(t, innerL, titleBaseline, tp);
            float metaX = innerL + tp.measureText(t) + 12f * u;
            tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tp.setTextSize(15f * u);
            tp.setColor(0x8CFFFFFF);
            c.drawText(meta, metaX, titleBaseline, tp);

            // timeline
            float barY = dockTop + padY + 24f * u + 12f * u;
            float barW = barRight - barL;
            p.setColor(0x33FFFFFF);
            c.drawRoundRect(barL, barY, barL + barW, barY + 7f * u, 3.5f * u, 3.5f * u, p);
            int pos = 0, dur = 0;
            try { if (videoMp != null && prepared) { pos = exoPos(videoMp); dur = exoDur(videoMp); } } catch (Throwable ignore) {}
            float frac = dur > 0 ? Math.min(1f, Math.max(0f, (float) pos / dur)) : 0f;
            float pw = Math.max(7f * u, barW * frac);
            p.setShader(new LinearGradient(barL, 0, barL + barW, 0, C_CYAN, C_VIOLET, Shader.TileMode.CLAMP));
            c.drawRoundRect(barL, barY, barL + pw, barY + 7f * u, 3.5f * u, 3.5f * u, p);
            p.setShader(null);
            if (dur > 0) {
                p.setColor(0xFFFFFFFF);
                c.drawCircle(barL + pw, barY + 3.5f * u, 8f * u, p);
            }

            // times
            float timesBaseline = barY + 7f * u + 10f * u + 15f * u;
            tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            tp.setTextSize(15f * u);
            tp.setColor(0x99FFFFFF);
            tp.setTextAlign(Paint.Align.LEFT);
            c.drawText(fmtH(pos), barL, timesBaseline, tp);
            tp.setTextAlign(Paint.Align.RIGHT);
            c.drawText(fmtH(dur), barL + barW, timesBaseline, tp);
            tp.setTextAlign(Paint.Align.LEFT);

            // buttons
            float cy = dockTop + dockH / 2f;
            float cur = btnsL;
            boolean playing = videoMp != null && prepared && videoMp.isPlaying();
            for (int i = 0; i < sizes.length; i++) {
                float size = sizes[i] * u;
                float bx = cur + size / 2f;
                int icon;
                if (i == 0) icon = 3;                       // next
                else if (i == 1) icon = playing ? 1 : 0;    // main pause/play
                else if (i == 2) icon = 4;                  // menu
                else icon = 5;                              // fullscreen
                drawBtn(c, bx, cy, size, u, i == 1, false, 1f, icon);
                cur += size + gap;
            }

            // key hints under the dock
            drawKeyHint(c, w, h, u, "", new String[][]{
                    {"OK", playing ? "暂停" : "播放"},
                    {"← →", "快退 / 快进"},
                    {"返回", "退出"}
            });

            if (visible) postInvalidateDelayed(400);
        }
    }
}
