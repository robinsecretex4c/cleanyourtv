package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.File;

/**
 * Fond vidéo muet plein écran, derrière les applis et la carte Compagnon (config.json "companion_video": true,
 * fichier companion.mp4 poussé avec le thème). Lecture en boucle, son coupé, recadrée pour remplir la zone
 * (center-crop), assombrie ("companion_video_dim", 0-90 %, 45 par défaut) pour que les vignettes restent
 * lisibles : la vidéo est posée au fond de la zone, sur son fond noir, avec une opacité de 1 - dim.
 *
 * Le lecteur n'existe que pendant que l'accueil est au premier plan : onPause le libère, ce qui rend le
 * décodeur vidéo matériel aux applis (YouTube, Netflix...) et la mémoire à la télé ; onResume le recrée.
 * Si la lecture échoue, la vue vidéo reste invisible et le panneau garde son fond normal.
 * Le fondu de la boucle est dans le fichier lui-même (fin fondue dans le début), d'où setLooping(true).
 */
final class CompanionVideo {
    static final String FILE_NAME = "companion.mp4";
    private static final long FADE_MS = 600;

    private File clip;
    private final TextureView video;
    private Surface surface;
    private MediaPlayer player;
    private boolean resumed;
    private boolean failed;
    private int generation;

    /**
     * Puts the video as the bottom layer of {@code area} (the home screen's root FrameLayout): above its plain
     * background, under everything else. Until it plays, or if it never does, the area looks as before.
     */
    static CompanionVideo behind(FrameLayout area, File clip, int dimPercent, android.view.View cover) {
        CompanionVideo v = new CompanionVideo(area.getContext(), clip, 1f - Math.max(0, Math.min(90, dimPercent)) / 100f);
        v.cover = cover;
        area.addView(v.video, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return v;
    }

    private final float shownAlpha;
    /** A view whose plain background would hide the video (the apps' root): cleared while it plays. */
    private android.view.View cover;
    private android.graphics.drawable.Drawable coverBackground;

    private CompanionVideo(Context ctx, File clip, float shownAlpha) {
        this.clip = clip;
        this.shownAlpha = shownAlpha;
        video = new TextureView(ctx);
        video.setAlpha(0f);
        video.setFocusable(false);
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surface = new Surface(st);
                start();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (player != null) cover(player.getVideoWidth(), player.getVideoHeight());
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                stop();
                if (surface != null) surface.release();
                surface = null;
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
    }

    void onResume() {
        resumed = true;
        start();
    }

    /** Plays another clip from now on; null leaves the plain black background. */
    void setClip(File f) {
        clip = f;
        failed = false;
        stop();
        start();
    }

    void onPause() {
        resumed = false;
        stop();
    }

    private void start() {
        if (!resumed || failed || surface == null || player != null || clip == null || !clip.isFile()) return;
        int gen = ++generation;
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setDataSource(clip.getPath());
            mp.setSurface(surface);
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
            mp.setOnVideoSizeChangedListener((p, w, h) -> cover(w, h));
            mp.setOnPreparedListener(p -> {
                if (gen != generation || !resumed) return;
                p.start();
                if (cover != null && coverBackground == null) {
                    coverBackground = cover.getBackground();
                    cover.setBackground(null);
                }
                video.animate().alpha(shownAlpha).setDuration(FADE_MS).start();
            });
            mp.setOnErrorListener((p, what, extra) -> {
                failed = true;   // until Home starts again: the panel keeps its normal background
                stop();
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            failed = true;
            stop();
        }
    }

    private void stop() {
        generation++;
        video.animate().cancel();
        video.setAlpha(0f);
        if (cover != null && coverBackground != null) {
            cover.setBackground(coverBackground);
            coverBackground = null;
        }
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
                // already released
            }
            player = null;
        }
    }

    /** Scales the clip to fill the view, cropping what overflows (center-crop). */
    private void cover(int videoW, int videoH) {
        int w = video.getWidth(), h = video.getHeight();
        if (videoW <= 0 || videoH <= 0 || w <= 0 || h <= 0) return;
        float s = Math.max((float) w / videoW, (float) h / videoH);
        Matrix m = new Matrix();
        m.setScale(videoW * s / w, videoH * s / h, w / 2f, h / 2f);
        video.setTransform(m);
    }
}
