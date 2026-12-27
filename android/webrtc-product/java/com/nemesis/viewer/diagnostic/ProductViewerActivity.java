package com.nemesis.viewer.diagnostic;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import static com.nemesis.viewer.diagnostic.MiciUi.*;
import android.graphics.Color;

import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import android.widget.TextView;
import com.nemesis.viewer.Discovery;
import com.nemesis.viewer.FeedPlaybackState;
import com.nemesis.viewer.LanOfferClient;
import com.nemesis.viewer.LanPairingClient;
import com.nemesis.viewer.ViewerSession;
import java.io.IOException;
import java.net.Proxy;
import java.net.URL;
import java.security.cert.Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;

public class ProductViewerActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private final ExecutorService discoveryWorker = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(1), runnable -> {
                Thread thread = new Thread(runnable, "comma-lan-discovery");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final DiscoveryLifecycle discoveryLifecycle = new DiscoveryLifecycle();
    private final EndpointRecovery endpointRecovery = new EndpointRecovery();
    private final ExecutorService pairingWorker = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(1), runnable -> {
                Thread thread = new Thread(runnable, "comma-viewer-pairing");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private Dialog enrollmentDialog;
    private boolean disconnected;
    private boolean searching;
    private int searchEpoch;
    private View settings;
    private final Runnable retryDiscovery = () -> search(null);
    private final WeakHashMap<SurfaceTexture, Boolean> ownedTextures = new WeakHashMap<>();
    private final Map<String, TextView> tileStatus = new HashMap<>();
    private final Map<String, FrameLayout> feedTiles = new HashMap<>();
    private final Map<String, FrameLayout> previewAreas = new HashMap<>();
    private final Map<String, Thumbnail> thumbnails = new HashMap<>();
    private final Map<String, FeedPlaybackState> feedPlayback = new HashMap<>();
    private final Map<String, AtomicLong> feedGeneration = new HashMap<>();
    private final Map<String, AtomicInteger> decodedWidth = new HashMap<>();
    private final Map<String, AtomicInteger> decodedHeight = new HashMap<>();
    private final Map<String, ThumbnailPlan.FreshnessRecovery> freshnessRecovery = new HashMap<>();
    private final ThumbnailPlan.Startup thumbnailStartup = new ThumbnailPlan.Startup();
    private final ThumbnailPlan.RetryWake retryWake = new ThumbnailPlan.RetryWake();
    private static final ThumbnailPlan.Leases DECODER_LEASES = new ThumbnailPlan.Leases();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable retryLease = () -> {
        retryWake.clear();
        reconcile();
    };
    private final Runnable playbackFreshness = this::checkPlaybackFreshness;
    private boolean liveThumbnails;
    private boolean multiviewSupported;
    private String pendingPrimaryFeed;
    private ProductPaneGeometry.Layout paneLayout;
    private boolean destroyed;
    private FrameLayout screen;
    private LinearLayout rail;
    private FrameLayout secondaryPane;
    private FrameLayout video;
    private TextureView textureView;
    private View cover;
    private String primaryState = "connecting";
    private String activePrimaryFeed;
    private MiciUi ui;
    private TextView status;
    private TextView welcome;
    private View connectionIcon;
    private View privacyIcon;
    private View mainMessage;
    private SurfaceTexture texture;
    private SurfaceDecoder.Target target;
    private ViewerSession session;
    private ProductConnection config;
    private ViewerCredentialVault credentialVault;
    private String selected = "ui";
    private boolean resumed;
    private int frameWidth;
    private int frameHeight;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        for (String feed : FeedSelectorModel.FEEDS) {
            feedPlayback.put(feed, new FeedPlaybackState(feed));
            feedGeneration.put(feed, new AtomicLong());
            decodedWidth.put(feed, new AtomicInteger());
            decodedHeight.put(feed, new AtomicInteger());
        }
        // Paint only this Activity window, including the gap before content
        // layout. The system bars and higher-priority OEM windows stay owned
        // by Android/the vehicle.
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        screen = new FrameLayout(this) {
            @Override protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(visibility);
                reconcile();
            }
        };
        // Keep the owned content rectangle flush to the Activity's content
        // bounds. Android/OEM system bars remain outside this view hierarchy.
        screen.setFitsSystemWindows(false);
        screen.setPadding(0, 0, 0, 0);
        screen.setBackgroundColor(Color.BLACK);
        ui = new MiciUi(this);
        rail = ui.column();
        rail.setBackgroundColor(INK);
        int pad = ui.px(10);
        rail.setPadding(pad, pad, pad, pad);
        screen.addView(rail, new FrameLayout.LayoutParams(1, 1));
        addIconButton(BACK, "Back", this::finish);
        rail.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
        addIconButton(SETTINGS, "Settings", this::showSettings);

        secondaryPane = new FrameLayout(this);
        secondaryPane.setClickable(false);
        for (String feed : FeedSelectorModel.FEEDS) addFeedTile(feed);

        video = ui.card(true);
        LinearLayout message = ui.column();
        message.setGravity(Gravity.CENTER);
        mainMessage = message;
        welcome = ui.text("NaruPilot Mirror", 46, WHITE, true);
        connectionIcon = ui.icon(SIGNAL, null, null);
        privacyIcon = ui.icon(LOCK, null, null);
        message.addView(connectionIcon, new LinearLayout.LayoutParams(ui.px(108), ui.px(108)));
        message.addView(privacyIcon, new LinearLayout.LayoutParams(ui.px(108), ui.px(108)));
        message.addView(welcome);
        welcome.setGravity(Gravity.CENTER);
        status = ui.text("Enroll sender", 24, MUTED, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(ui.px(20), ui.px(14), ui.px(20), ui.px(14));
        message.addView(status);
        video.addView(message, new FrameLayout.LayoutParams(-1, -1));
        video.addOnLayoutChangeListener((view, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) -> fitVideo());
        screen.addView(video, new FrameLayout.LayoutParams(1, 1, Gravity.LEFT | Gravity.TOP));
        screen.addView(secondaryPane, new FrameLayout.LayoutParams(-1, -1));
        screen.addOnLayoutChangeListener((view, left, top, right, bottom,
                                          oldLeft, oldTop, oldRight, oldBottom) -> applyPaneLayout());
        refreshFeedTiles();
        setContentView(screen);
        liveThumbnails = getSharedPreferences("viewer_settings", MODE_PRIVATE).getBoolean("multiview", false);
        credentialVault = new ViewerCredentialVault(this);
        try {
            ViewerCredentialVault.Record saved = credentialVault.load();
            if (saved != null) config = new ProductConnection(saved.host, saved.port, saved.credential,
                    saved.certificatePem, saved.deviceId, saved.routeInterface);
        } catch (Exception unavailable) {
            // Do not log enrollment data or secrets. Re-pairing remains explicit in Settings.
            disconnected = true;
            status.setText("Pair again in Settings");
        }
        if (config != null) status.setText("Connecting");
        refreshPrimary();
    }

    private void refreshPrimary() {
        boolean live = cover != null && cover.getVisibility() == View.INVISIBLE;
        mainMessage.setVisibility(live ? View.GONE : View.VISIBLE);
        ui.border(video, live ? GREEN : failedFeeds.contains(selected) ? RED : MUTED);
        boolean denied = "permission_denied".equals(primaryState);
        boolean unavailable = "feed_unavailable".equals(primaryState);
        boolean rejected = denied || "authentication_failed".equals(primaryState) || "trust_failed".equals(primaryState);
        if (live) return;
        connectionIcon.setVisibility(rejected ? View.GONE : View.VISIBLE);
        privacyIcon.setVisibility(rejected ? View.VISIBLE : View.GONE);
        status.setTextColor(rejected || unavailable ? AMBER : MUTED);
        welcome.setText(config == null ? "NaruPilot Mirror" : FeedSelectorModel.title(selected));
    }

    private View addIconButton(int icon, String description, Runnable action) {
        View button = ui.icon(icon, description, action);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, ui.px(98));
        lp.bottomMargin = ui.px(8);
        rail.addView(button, lp);
        return button;
    }

    private void addFeedTile(String feed) {
        FrameLayout tile = ui.card(false);
        FrameLayout previewArea = new FrameLayout(this);
        tile.addView(previewArea, new FrameLayout.LayoutParams(-1, -1));
        TextView preview = ui.text("", 21, MUTED, false);
        preview.setGravity(Gravity.CENTER);
        preview.setPadding(ui.px(8), ui.px(42), ui.px(8), 0);
        if ("driver".equals(feed)) {
            View privacy = ui.icon(LOCK, null, null);
            previewArea.addView(privacy, new FrameLayout.LayoutParams(ui.px(76), ui.px(76), Gravity.CENTER));
            preview.setPadding(ui.px(8), ui.px(110), ui.px(8), 0);
        }
        previewArea.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        MiciUi.Badge title = ui.new Badge(FeedSelectorModel.shortTitle(feed));
        ui.badge(tile, title, false);
        tileStatus.put(feed, preview);
        feedTiles.put(feed, tile);
        previewAreas.put(feed, previewArea);
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setOnClickListener(view -> select(feed));
        tile.setContentDescription(FeedSelectorModel.title(feed));
        secondaryPane.addView(tile, new FrameLayout.LayoutParams(1, 1));
    }

    private void applyPaneLayout() {
        if (screen == null || screen.getWidth() <= 0 || screen.getHeight() <= 0) return;
        int width = screen.getWidth();
        int height = screen.getHeight();
        ProductPaneGeometry.Layout next = ProductPaneGeometry.calculate(width, height,
                dp(48) + 2 * ui.px(10), dp(320), dp(160), Math.max(dp(48), ui.px(144)));
        int buttonHeight = Math.min(Math.max(dp(48), ui.px(98)), Math.max(1, (height - ui.px(36)) / 2));
        for (int i = 0; i <= 2; i += 2) {
            View button = rail.getChildAt(i);
            ViewGroup.LayoutParams lp = button.getLayoutParams();
            if (lp.height != buttonHeight) {
                lp.height = buttonHeight;
                button.setLayoutParams(lp);
            }
        }
        boolean wasSupported = multiviewSupported;
        paneLayout = next;
        multiviewSupported = next.multiviewSupported;
        if (multiviewSupported) {
            setBounds(rail, 0, 0, next.rail.width, height);
            setBounds(video, next.primary.x, next.primary.y, next.primary.width, next.primary.height);
            secondaryPane.setVisibility(View.VISIBLE);
            placeSecondaryCards();
        } else {
            secondaryPane.setVisibility(View.GONE);
            int fallbackRail = Math.min(dp(80), Math.max(dp(48) + 2 * ui.px(10), width / 8));
            int gap = Math.min(dp(4), Math.max(0, width - fallbackRail));
            if (width > fallbackRail + gap + dp(48)) {
                setBounds(rail, 0, 0, fallbackRail, height);
                setBounds(video, fallbackRail + gap, 0, width - fallbackRail - gap, height);
            } else {
                setBounds(rail, 0, 0, 0, height);
                setBounds(video, 0, 0, width, height);
            }
            if (liveThumbnails) detachThumbnails();
        }
        refreshFeedTiles();
        fitVideo();
        if (multiviewSupported && !wasSupported && liveThumbnails) main.post(this::reconcile);
    }

    private void setBounds(View view, int x, int y, int width, int height) {
        ViewGroup.LayoutParams current = view.getLayoutParams();
        if (current instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) current;
            if (old.width == width && old.height == height && old.leftMargin == x && old.topMargin == y) return;
        }
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height, Gravity.LEFT | Gravity.TOP);
        params.leftMargin = x;
        params.topMargin = y;
        view.setLayoutParams(params);
    }

    private void placeSecondaryCards() {
        if (paneLayout == null || !multiviewSupported) return;
        List<String> cards = FeedSelectorModel.secondaryCards(selected);
        for (int index = 0; index < cards.size(); index++) {
            String feed = cards.get(index);
            FrameLayout card = feedTiles.get(feed);
            ProductPaneGeometry.Bounds slot;
            switch (index) {
                case 0: slot = paneLayout.secondaryTop; break;
                case 1: slot = paneLayout.secondaryMiddle; break;
                case 2: slot = paneLayout.secondaryBottom; break;
                default: throw new IllegalArgumentException("three secondary slots only");
            }
            setBounds(card, slot.x, slot.y, slot.width, slot.height);
        }
    }

    private void refreshFeedTiles() {
        for (Map.Entry<String, TextView> item : tileStatus.entrySet()) {
            String feed = item.getKey();
            String state = FeedSelectorModel.previewStatus(feed, selected);
            item.getValue().setText(blockedPreviews.containsKey(feed) ? blockedPreviews.get(feed)
                    : "driver".equals(feed) ? "Consent required" : "Tap to view");
            FrameLayout tile = feedTiles.get(feed);
            tile.setContentDescription(FeedSelectorModel.title(feed) + ", " + state);
            tile.setVisibility(multiviewSupported && !feed.equals(selected) ? View.VISIBLE : View.GONE);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (config == null && !disconnected) beginSearch();
        reconcile();
        main.removeCallbacks(playbackFreshness);
        main.post(playbackFreshness);
    }

    @Override protected void onPause() {
        resumed = false;
        endpointRecovery.cancel();
        main.removeCallbacks(playbackFreshness);
        closeSettings();
        dismissEnrollment();
        detachVideo();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        reconcile();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        endpointRecovery.cancel();
        main.removeCallbacks(playbackFreshness);
        detachVideo();
        config = null;
        timer.shutdownNow();
        dismissEnrollment();
        discoveryLifecycle.close();
        discoveryWorker.shutdownNow();
        pairingWorker.shutdownNow();
        super.onDestroy();
    }

    // Sender authorization and source availability govern each requested feed.
    private void setLiveThumbnails(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("UI thread required");
        if (liveThumbnails == enabled) return;
        liveThumbnails = enabled;
        getSharedPreferences("viewer_settings", MODE_PRIVATE).edit().putBoolean("multiview", enabled).apply();
        if (enabled && !multiviewSupported) {
            status.setText("Multiview unavailable at this size");
            return;
        }
        if (!enabled) {
            detachThumbnails();
        } else {
            for (String feed : FeedSelectorModel.FEEDS) {
                if (!feed.equals(selected)) recoveryFor(feed).recovered();
            }
            if (target != null) {
                thumbnailStartup.primaryStarted(SystemClock.uptimeMillis());
                if ("receiving".equals(primaryState)) thumbnailStartup.primaryReady();
                else if ("trust_failed".equals(primaryState) || "authentication_failed".equals(primaryState)) {
                    thumbnailStartup.primaryRejected();
                }
            }
        }
        // The primary video and its authenticated transport do not change when
        // the user toggles preview panes.
        reconcile();
    }

    private boolean videoVisible() {
        return !destroyed && resumed && !disconnected && !searching && hasWindowFocus() && config != null
                && video.getWindowVisibility() == View.VISIBLE && video.isShown();
    }

    // Read back once on a fault only. Never keep cabin pixels. Unverified
    // driving state limits every still to three seconds from presentation.
    private final Map<String, Still> stills = new HashMap<>();
    // A rejected thumbnail has no decoder lease. Retry only after an explicit
    // selection, a new viewer lifetime, or re-enabling multiview.
    private final Map<String, String> blockedPreviews = new HashMap<>();
    private final java.util.Set<String> failedFeeds = new java.util.HashSet<>();

    private final class Still implements Runnable {
        final FrameLayout layer = new FrameLayout(ProductViewerActivity.this);
        final TextView age = ui.text("", 22, WHITE, true);
        final long presented;
        final String feed;
        Still(String id, FrameLayout parent, android.graphics.Bitmap image, long time) {
            feed = id;
            presented = time;
            android.widget.ImageView still = new android.widget.ImageView(ProductViewerActivity.this);
            still.setImageBitmap(image);
            android.graphics.ColorMatrix matrix = new android.graphics.ColorMatrix();
            matrix.setSaturation(0);
            still.setColorFilter(new android.graphics.ColorMatrixColorFilter(matrix));
            still.setAlpha(.48f);
            layer.setBackgroundColor(Color.BLACK);
            layer.addView(still, new FrameLayout.LayoutParams(-1, -1));
            age.setGravity(Gravity.CENTER);
            age.setBackgroundColor(0xdd771919);
            age.setPadding(0, ui.px(10), 0, ui.px(10));
            layer.addView(age, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
            parent.addView(layer, new FrameLayout.LayoutParams(-1, -1));
        }
        public void run() {
            if (stills.get(feed) != this) return;
            long elapsed = SystemClock.elapsedRealtime() - presented;
            if (elapsed >= 3000) { dropStill(feed); return; }
            age.setText("Frozen  ·  " + elapsed / 1000 + "s ago");
            main.postDelayed(this, 1000 - elapsed % 1000);
        }
    }

    private void dropStill(String feed) {
        Still old = stills.remove(feed);
        if (old != null) {
            main.removeCallbacks(old);
            // TextureView can report presentation inside KitKat's display-list
            // traversal. Hide now, but never splice its sibling array mid-draw.
            old.layer.setVisibility(View.GONE);
            main.post(() -> {
                if (old.layer.getParent() instanceof ViewGroup) {
                    ((ViewGroup) old.layer.getParent()).removeView(old.layer);
                }
            });
        }
    }

    private void tileState(String feed, String state, FrameLayout tile, TextureView source,
                           long presented, boolean displayed) {
        if (displayed || "sharing_off".equals(state) || "permission_denied".equals(state)
                || "authentication_failed".equals(state) || "trust_failed".equals(state)) {
            dropStill(feed);
            failedFeeds.remove(feed);
        }
        if (fault(state)) failedFeeds.add(feed);
        ui.border(tile, displayed ? GREEN : failedFeeds.contains(feed) ? RED : MUTED);
        if (!("reconnecting".equals(state) || "stale".equals(state)) || "driver".equals(feed)
                || presented <= 0 || SystemClock.elapsedRealtime() - presented >= 3000
                || stills.containsKey(feed) || source == null || !source.isAvailable()
                || source.getWidth() < 1 || source.getHeight() < 1) return;
        int w = Math.min(source.getWidth(), 480);
        int h = Math.max(1, w * source.getHeight() / source.getWidth());
        if (h > 480) return;
        try {
            android.graphics.Bitmap bitmap = source.getBitmap(w, h);
            if (bitmap == null) return;
            Still still = new Still(feed, tile, bitmap, presented);
            stills.put(feed, still);
            still.run();
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            // A lost surface or low memory leaves the opaque cover in place.
        }
    }

    private void checkPlaybackFreshness() {
        if (!resumed || destroyed) return;
        long now = SystemClock.elapsedRealtime();
        boolean restartPrimary = false;
        if (activePrimaryFeed != null && target != null) {
            FeedPlaybackState.Snapshot snapshot = feedPlayback.get(activePrimaryFeed).snapshot(
                    now, FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
            if (snapshot.status == FeedPlaybackState.Status.STALE) {
                tileState(activePrimaryFeed, "stale", video, textureView, snapshot.lastTextureUpdateAtMs, false);
                status.setText("Reconnecting");
                recoveryFor(activePrimaryFeed).failed(SystemClock.uptimeMillis());
                if (pendingPrimaryFeed != null) {
                    showPrimary(pendingPrimaryFeed);
                } else {
                    detachPrimary();
                    restartPrimary = true;
                }
            }
        }
        for (String feed : FeedSelectorModel.FEEDS) {
            Thumbnail thumbnail = thumbnails.get(feed);
            if (thumbnail == null) continue;
            FeedPlaybackState.Snapshot snapshot = feedPlayback.get(feed).snapshot(
                    now, FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
            if (snapshot.status == FeedPlaybackState.Status.STALE) {
                tileState(feed, "stale", feedTiles.get(feed), thumbnail.view, snapshot.lastTextureUpdateAtMs, false);
                recoveryFor(feed).failed(SystemClock.uptimeMillis());
                thumbnails.remove(feed);
                thumbnail.detach();
            }
        }
        if (restartPrimary) main.postDelayed(this::reconcile, 250);
        main.postDelayed(playbackFreshness, 250);
    }

    private ThumbnailPlan.FreshnessRecovery recoveryFor(String feed) {
        ThumbnailPlan.FreshnessRecovery state = freshnessRecovery.get(feed);
        if (state == null) {
            state = new ThumbnailPlan.FreshnessRecovery();
            freshnessRecovery.put(feed, state);
        }
        return state;
    }

    private void reconcile() {
        if (video == null) return;
        if (!videoVisible()) {
            detachVideo();
            return;
        }
        if (textureView == null) {
            if ("Connected".contentEquals(status.getText())) status.setText("Connecting");
            textureView = new TextureView(this);
            textureView.setSurfaceTextureListener(this);
            cover = new View(this);
            cover.setBackgroundColor(Color.BLACK);
            video.addView(textureView, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            video.addView(cover, 1, new FrameLayout.LayoutParams(-1, -1));
        }
        if (textureView.isAvailable()) startPrimary(textureView.getSurfaceTexture());
        if (target == null || !liveThumbnails || !multiviewSupported || !thumbnailStartup.admitsThumbnails()) return;
        for (String feed : ThumbnailPlan.subscriptions(selected, true, true)) {
            if (feed.equals(selected) || feed.equals(pendingPrimaryFeed)
                    || blockedPreviews.containsKey(feed) || thumbnails.containsKey(feed)) continue;
            long now = SystemClock.uptimeMillis();
            long startupDelay = thumbnailStartup.delay(now);
            long feedRetryDelay = recoveryFor(feed).delay(now);
            ThumbnailPlan.RetryAction retryAction =
                    ThumbnailPlan.retryAction(startupDelay, feedRetryDelay);
            if (retryAction == ThumbnailPlan.RetryAction.WAIT_FOR_STARTUP) {
                scheduleReconcile(startupDelay);
                break;
            }
            if (retryAction == ThumbnailPlan.RetryAction.DEFER_FEED) {
                scheduleReconcile(feedRetryDelay);
                // A retry gate applies to this feed. Keep evaluating the
                // other public feeds so one stale decoder cannot starve them.
                continue;
            }
            if (!DECODER_LEASES.acquire(feed)) {
                waitForLease();
                continue;
            }
            thumbnailStartup.thumbnailMounted(now);
            Thumbnail thumbnail = new Thumbnail(feed, config);
            thumbnails.put(feed, thumbnail);
            thumbnail.mount();
        }
    }

    private void waitForLease() {
        // Another Activity can still be shutting down its codec.
        scheduleReconcile(250);
    }

    private void scheduleReconcile(long delay) {
        long now = SystemClock.uptimeMillis();
        if (!retryWake.schedule(now, delay)) return;
        main.removeCallbacks(retryLease);
        main.postAtTime(retryLease, retryWake.deadlineUptimeMs());
    }

    private void cancelScheduledReconcile() {
        main.removeCallbacks(retryLease);
        retryWake.clear();
    }

    private void releaseLease(String feed) {
        // Release can arrive on the decoder worker or during a GL detach.
        main.post(() -> {
            DECODER_LEASES.release(feed);
            if (destroyed) return;
            if (feed.equals(pendingPrimaryFeed) && videoVisible()) {
                showPrimary(feed);
            } else {
                reconcile();
            }
        });
    }

    private void detachVideo() {
        cancelScheduledReconcile();
        for (String feed : FeedSelectorModel.FEEDS) dropStill(feed);
        failedFeeds.clear();
        detachThumbnails();
        detachPrimary();
    }

    private void detachThumbnails() {
        blockedPreviews.clear();
        for (String feed : FeedSelectorModel.FEEDS) if (!feed.equals(selected)) {
            dropStill(feed);
            failedFeeds.remove(feed);
            ui.border(feedTiles.get(feed), failedFeeds.contains(feed) ? RED : MUTED);
        }
        for (Thumbnail thumb : thumbnails.values()) thumb.detach();
        thumbnails.clear();
        refreshFeedTiles();
    }

    private void detachPrimary() {
        if (textureView == null) return;
        if (cover != null) cover.setVisibility(View.VISIBLE);
        // Removing the view detaches its GL consumer before Target can release.
        video.removeView(textureView);
        video.removeView(cover);
        stopAttempt();
        textureView = null;
        cover = null;
        if ("Connected".contentEquals(status.getText())) status.setText("Connecting");
        refreshPrimary();
    }

    private void stopAttempt() {
        pendingPrimaryFeed = null;
        endpointRecovery.cancel();
        ViewerSession old = session;
        session = null;
        primaryState = "connecting";
        if (activePrimaryFeed != null) {
            feedPlayback.get(activePrimaryFeed).closeTrack(feedGeneration.get(activePrimaryFeed).get());
            activePrimaryFeed = null;
        }
        if (cover != null) cover.setVisibility(View.VISIBLE);
        if (target != null) target.detach();
        target = null;
        texture = null;
        if (old != null) old.close();
    }

    private void select(String feed) {
        if (config == null || disconnected || searching) return;
        if (!FeedSelectorModel.supports(feed) || feed.equals(pendingPrimaryFeed)) return;
        if (feed.equals(selected)) {
            if (pendingPrimaryFeed != null) {
                pendingPrimaryFeed = null;
                if ("receiving".equals(primaryState) && feedPlayback.get(selected).snapshot(
                        SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS)
                        .status == FeedPlaybackState.Status.RECEIVING) {
                    status.setText(primaryReceivingStatus());
                    refreshPrimary();
                }
                reconcile();
            } else if ("driver".equals(feed) && "permission_denied".equals(primaryState)) {
                showPrimary(feed);
            }
            return;
        }
        pendingPrimaryFeed = null;
        Thumbnail promoted = thumbnails.remove(feed);
        if (promoted != null && selected.equals(activePrimaryFeed)
                && videoVisible() && target != null && session != null
                && feedPlayback.get(selected).snapshot(SystemClock.elapsedRealtime(),
                        FeedPlaybackState.DEFAULT_STALE_AFTER_MS).status == FeedPlaybackState.Status.RECEIVING) {
            // Keep the old feed visibly selected until the target thumbnail's
            // decoder has returned its lease. Never reuse its or our old pixel queue.
            pendingPrimaryFeed = feed;
            status.setText(primaryReceivingStatus());
            refreshPrimary();
            promoted.detach();
            return;
        }
        if (promoted != null) promoted.detach();
        showPrimary(feed);
    }

    private String primaryReceivingStatus() {
        return pendingPrimaryFeed == null ? "Connected"
                : "Preparing " + FeedSelectorModel.title(pendingPrimaryFeed)
                  + " · showing " + FeedSelectorModel.title(selected);
    }

    private void showPrimary(String feed) {
        pendingPrimaryFeed = null;
        dropStill(selected);
        failedFeeds.remove(selected);
        dropStill(feed);
        failedFeeds.remove(feed);
        blockedPreviews.remove(feed);
        selected = feed;
        status.setText("Connecting");
        recoveryFor(feed).recovered();
        refreshFeedTiles();
        placeSecondaryCards();
        detachPrimary();
        reconcile();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int width, int height) {
        if (videoVisible() && textureView != null && textureView.getSurfaceTexture() == available) reconcile();
    }

    private void startPrimary(SurfaceTexture available) {
        if (target != null || available == null) return;
        long retryDelay = recoveryFor(selected).delay(SystemClock.uptimeMillis());
        if (retryDelay > 0L) {
            scheduleReconcile(retryDelay);
            return;
        }
        if (!DECODER_LEASES.acquire(selected)) {
            waitForLease();
            return;
        }
        String feedId = selected;
        activePrimaryFeed = feedId;
        texture = available;
        ownedTextures.put(available, Boolean.TRUE);
        frameWidth = frameHeight = 0;
        decodedWidth.get(feedId).set(0);
        decodedHeight.get(feedId).set(0);
        target = new SurfaceDecoder.Target(available, () -> releaseLease(feedId), (w, h) -> {
            decodedWidth.get(feedId).set(w);
            decodedHeight.get(feedId).set(h);
            runOnUiThread(() -> {
                if (texture != available) return;
                frameWidth = w;
                frameHeight = h;
                fitVideo();
            });
        });
        SurfaceDecoder.Target current = target;
        ProductConnection enrolled = config;
        if (liveThumbnails) thumbnailStartup.primaryStarted(SystemClock.uptimeMillis());
        final ViewerSession[] owner = new ViewerSession[1];
        owner[0] = new ViewerSession(timer, feed -> {
            long generation = feedGeneration.get(feed).get();
            return DiagnosticPeer.routed(enrolled.endpoint, enrolled.bearer, enrolled.trust,
                    enrolled.routeInterface, feed, "primary", current::open,
                    () -> feedPlayback.get(feed).accessUnitReceived(generation));
        }, new ViewerSession.Listener() {
            @Override public void onFrame(String feed, byte[] marker) {
                if (marker == null || marker.length == 0) return;
                long generation = feedGeneration.get(feed).get();
                feedPlayback.get(feed).decoderOutputEvent(generation,
                        decodedWidth.get(feed).get(), decodedHeight.get(feed).get(),
                        SystemClock.elapsedRealtime());
            }
            @Override public void onState(String state, String feed) {
                FeedPlaybackState playback = feedPlayback.get(feed);
                long generation = feedGeneration.get(feed).get();
                if ("connecting".equals(state)) {
                    decodedWidth.get(feed).set(0);
                    decodedHeight.get(feed).set(0);
                    generation = playback.beginTrack(true);
                    feedGeneration.get(feed).set(generation);
                } else if ("stale".equals(state) || "reconnecting".equals(state)) {
                    playback.snapshot(SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                } else if ("trust_failed".equals(state) || "authentication_failed".equals(state) || "sharing_off".equals(state)
                        || "permission_denied".equals(state) || "feed_unavailable".equals(state)) {
                    if ("driver".equals(feed) && "permission_denied".equals(state)) playback.revokeAuthorization();
                    else playback.closeTrack(generation);
                }
                final long callbackGeneration = generation;
                runOnUiThread(() -> {
                    if (target != current || feedGeneration.get(feed).get() != callbackGeneration) return;
                    FeedPlaybackState.Snapshot snapshot = playback.snapshot(
                            SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                    boolean textureUpdated = snapshot.status == FeedPlaybackState.Status.RECEIVING && snapshot.textureUpdates > 0;
                    if ("receiving".equals(state)) {
                        primaryState = textureUpdated ? "receiving" : "waiting_texture";
                    } else {
                        primaryState = state;
                    }
                    tileState(feed, state, video, textureView, snapshot.lastTextureUpdateAtMs,
                            "receiving".equals(state) && textureUpdated);
                    cover.setVisibility("receiving".equals(state) && textureUpdated
                            ? View.INVISIBLE : View.VISIBLE);
                    refreshPrimary();
                    switch (state) {
                        case "receiving":
                            status.setText(textureUpdated ? primaryReceivingStatus() : "Waiting for video");
                            if (liveThumbnails && textureUpdated) {
                                thumbnailStartup.primaryReady();
                                reconcile();
                            }
                            break;
                        case "trust_failed":
                        case "authentication_failed":
                            status.setText("trust_failed".equals(state) ? "Certificate rejected" :
                                    "Credential rejected");
                            if (liveThumbnails) thumbnailStartup.primaryRejected();
                            break;
                        case "sharing_off":
                            status.setText("Mirroring off");
                            break;
                        case "permission_denied":
                            status.setText("driver".equals(feed) ? "Driver view requires sender permission and local consent"
                                    : "Selected feed denied by sender");
                            // Authorization is per feed. A denied primary does
                            // not prevent separately authorized road feeds.
                            if (liveThumbnails) reconcile();
                            break;
                        case "feed_unavailable":
                            status.setText("Feed unavailable · retrying");
                            if (liveThumbnails) reconcile();
                            break;
                        case "reconnecting":
                        case "stale":
                            status.setText("Reconnecting");
                            startEndpointRecovery(enrolled, owner[0], current);
                            break;
                        default:
                            // A retry attempt does not restore playback. Keep the loss
                            // message stable until a fresh, validated frame arrives.
                            if (!"Reconnecting".contentEquals(status.getText())) status.setText("Connecting");
                    }
                });
            }
        });
        session = owner[0];
        session.switchFeed(selected);
    }

    private void startEndpointRecovery(ProductConnection enrolled, ViewerSession owner, SurfaceDecoder.Target view) {
        if (!resumed || destroyed || owner == null || session != owner || target != view || config != enrolled) return;
        EndpointRecovery.Attempt attempt = endpointRecovery.begin();
        if (attempt == null) return;
        try {
            discoveryWorker.execute(() -> {
                Discovery.NetworkRoute route = null;
                Discovery.Result result = null;
                try {
                    route = Discovery.routeForHost(enrolled.host,
                            enrolled.routeInterface.isEmpty() ? null : enrolled.routeInterface);
                    result = Discovery.discover(route, attempt.cancellation);
                } catch (IOException | SecurityException unavailable) {
                    // Keep the previous enrollment intact; manual recovery remains available.
                }
                boolean identityVerified = false;
                boolean identityRejected = false;
                boolean sameSelectedRoute = false;
                if (result != null && route != null && route.containsHost(result.host)) {
                    try {
                        Discovery.NetworkRoute beforeTls = Discovery.routeForHost(result.host, route.interfaceName());
                        if (!route.sameRoute(beforeTls) || !beforeTls.containsHost(result.host)) {
                            throw new IOException("Selected route changed before identity verification");
                        }
                        verifyRecoveredIdentity(enrolled, result.host, result.port, beforeTls.localAddress());
                        Discovery.NetworkRoute afterTls = Discovery.routeForHost(result.host, route.interfaceName());
                        sameSelectedRoute = beforeTls.sameRoute(afterTls) && afterTls.containsHost(result.host);
                        identityVerified = sameSelectedRoute;
                    } catch (javax.net.ssl.SSLHandshakeException | SSLPeerUnverifiedException untrusted) {
                        identityRejected = true;
                    } catch (IOException temporarilyUnavailable) {
                        // No credentials were sent; a later bounded retry may verify the same pinned identity.
                    }
                }
                if (identityRejected) {
                    if (endpointRecovery.rejectIdentity(attempt)) main.post(() -> {
                        if (!destroyed && resumed && session == owner && target == view && config == enrolled) {
                            status.setText("Discovered sender identity rejected; saved trust was not changed");
                        }
                    });
                    return;
                }
                EndpointRecovery.Suggestion suggestion = endpointRecovery.complete(attempt,
                        enrolled.host, result == null ? null : result.host,
                        result == null ? 0 : result.port, route == null ? "" : route.interfaceName(),
                        sameSelectedRoute, identityVerified);
                if (suggestion == null) {
                    return;
                }
                main.post(() -> {
                    if (!endpointRecovery.isCurrent(suggestion) || destroyed || !resumed ||
                            session != owner || target != view || config != enrolled) {
                        endpointRecovery.dismiss(suggestion);
                        return;
                    }
                    if (!endpointRecovery.accept(suggestion)) return;
                    installRecoveredEndpoint(enrolled, suggestion, suggestion.routeInterface);
                });
            });
        } catch (RejectedExecutionException busy) {
            endpointRecovery.cancel();
        }
    }

    private static void verifyRecoveredIdentity(ProductConnection enrolled, String host, int port,
                                                String localAddress) throws IOException {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) new URL(ProductConnection.endpoint(host,
                    Integer.toString(port))).openConnection(Proxy.NO_PROXY);
            connection.setSSLSocketFactory(LanOfferClient.boundTlsSocketFactory(enrolled.trust, localAddress));
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            connection.setRequestMethod("GET");
            int response = connection.getResponseCode();
            Certificate[] chain = connection.getServerCertificates();
            Certificate pinned = enrolled.trust.getCertificate("enrolled-sender");
            if (chain == null || chain.length == 0 || pinned == null ||
                    !pinned.equals(chain[0])) {
                throw new SSLPeerUnverifiedException("Recovered endpoint did not prove the enrolled identity");
            }
            if (response != 405) throw new IOException("Recovered endpoint is not ready for signaling");
        } catch (SSLPeerUnverifiedException rejected) {
            throw rejected;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Could not verify enrolled sender identity", error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void installRecoveredEndpoint(ProductConnection enrolled,
                                          EndpointRecovery.Suggestion suggestion,
                                          String routeInterface) {
        status.setText("Sender identity verified; reconnecting…");
        try {
            pairingWorker.execute(() -> {
                ProductConnection updated = null;
                String failure = null;
                try {
                    updated = enrolled.atEndpoint(suggestion.host, Integer.toString(suggestion.port), routeInterface);
                } catch (Exception rejected) {
                    failure = "Could not save the approved address; the previous enrollment remains active";
                }
                final ProductConnection result = updated;
                final String error = failure;
                main.post(() -> {
                    if (destroyed || config != enrolled || disconnected || searching || !resumed) return;
                    if (result == null) {
                        status.setText(error == null ? "Address update failed" : error);
                        return;
                    }
                    credentialVault.save(result);
                    config = result;

                    if (resumed) {
                        detachVideo();
                        reconcile();
                    }
                });
            });
        } catch (RejectedExecutionException busy) {
            status.setText("Address update is busy; the saved connection is unchanged");
        }
    }

    private final class Thumbnail implements TextureView.SurfaceTextureListener {
        private final String feed;
        private final ProductConnection enrolled;
        private final FrameLayout frame = new FrameLayout(ProductViewerActivity.this);
        private final TextureView view = new TextureView(ProductViewerActivity.this);
        private final TextView shade = ui.text("", 21, MUTED, false);
        private SurfaceDecoder.Target output;
        private ViewerSession playback;
        private boolean retired;
        private boolean targetOwnsLease;
        private int width;
        private int height;
        private final FeedPlaybackState playbackState;
        private final AtomicLong generation = new AtomicLong();
        private final AtomicInteger decoderWidth = new AtomicInteger();
        private final AtomicInteger decoderHeight = new AtomicInteger();

        Thumbnail(String feed, ProductConnection enrolled) {
            this.feed = feed;
            this.enrolled = enrolled;
            this.playbackState = feedPlayback.get(feed);
        }

        void mount() {
            view.setSurfaceTextureListener(this);
            shade.setGravity(Gravity.CENTER);
            shade.setPadding(ui.px(10), ui.px(44), ui.px(10), 0);
            shade.setBackgroundColor(Color.BLACK);
            shade.setText("Connecting");
            frame.setBackgroundColor(Color.BLACK);
            frame.addView(view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            frame.addView(shade, new FrameLayout.LayoutParams(-1, -1));
            frame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fit());
            frame.setOnClickListener(v -> select(feed));
            frame.setContentDescription(FeedSelectorModel.title(feed) + " preview");
            FrameLayout tile = feedTiles.get(feed);
            tileStatus.get(feed).setVisibility(View.GONE);
            previewAreas.get(feed).addView(frame, new FrameLayout.LayoutParams(-1, -1));
        }

        void detach() {
            retired = true;
            shade.setVisibility(View.VISIBLE);
            playbackState.closeTrack(generation.get());
            // Close media before dropping the last Surface reference, but let GL
            // detach before Target releases the retained SurfaceTexture.
            if (playback != null) playback.close();
            previewAreas.get(feed).removeView(frame);
            ui.border(feedTiles.get(feed), failedFeeds.contains(feed) ? RED : MUTED);
            tileStatus.get(feed).setVisibility(View.VISIBLE);
            if (!targetOwnsLease) releaseLease(feed);
        }

        @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int w, int h) {
            if (retired || targetOwnsLease) return;
            output = new SurfaceDecoder.Target(available, () -> releaseLease(feed), (sw, sh) -> {
                decoderWidth.set(sw);
                decoderHeight.set(sh);
                main.post(() -> {
                    if (retired || output == null) return;
                    width = sw;
                    height = sh;
                    fit();
                });
            });
            targetOwnsLease = true;
            SurfaceDecoder.Target current = output;
            playback = new ViewerSession(timer, id -> {
                long attemptGeneration = generation.get();
                return DiagnosticPeer.routed(enrolled.endpoint, enrolled.bearer, enrolled.trust,
                        enrolled.routeInterface, id, "secondary", current::open,
                        () -> playbackState.accessUnitReceived(attemptGeneration));
            }, new ViewerSession.Listener() {
                @Override public void onFrame(String id, byte[] marker) {
                    if (marker == null || marker.length == 0) return;
                    playbackState.decoderOutputEvent(generation.get(), decoderWidth.get(), decoderHeight.get(),
                            SystemClock.elapsedRealtime());
                }
                @Override public void onState(String state, String id) {
                    if ("connecting".equals(state)) {
                        decoderWidth.set(0);
                        decoderHeight.set(0);
                        generation.set(playbackState.beginTrack(true));
                    } else if ("stale".equals(state) || "reconnecting".equals(state)) {
                        playbackState.snapshot(SystemClock.elapsedRealtime(),
                                FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                    } else if ("trust_failed".equals(state) || "authentication_failed".equals(state) || "sharing_off".equals(state)
                            || "permission_denied".equals(state) || "feed_unavailable".equals(state)) {
                        if ("driver".equals(id) && "permission_denied".equals(state)) playbackState.revokeAuthorization();
                        else playbackState.closeTrack(generation.get());
                    }
                    final long callbackGeneration = generation.get();
                    main.post(() -> {
                        if (retired || output != current || generation.get() != callbackGeneration) return;
                        FeedPlaybackState.Snapshot snapshot = playbackState.snapshot(
                                SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                        boolean live = "receiving".equals(state) && snapshot.status == FeedPlaybackState.Status.RECEIVING && snapshot.textureUpdates > 0;
                        shade.setVisibility(live ? View.INVISIBLE : View.VISIBLE);
                        tileState(feed, state, feedTiles.get(feed), view, snapshot.lastTextureUpdateAtMs, live);
                        shade.setText("connecting".equals(state) ? "Connecting" :
                                "receiving".equals(state) ? "Waiting for video" :
                                "permission_denied".equals(state) ? ("driver".equals(id) ? "Consent required"
                                        : "Access denied in MICI") :
                                        "sharing_off".equals(state) ? "Mirroring off" :
                                        "feed_unavailable".equals(state) ? "Unavailable · retrying" :
                                                "Preview unavailable");
                        if (("permission_denied".equals(state) || "sharing_off".equals(state))
                                && thumbnails.get(feed) == Thumbnail.this) {
                            blockedPreviews.put(feed, shade.getText().toString());
                            thumbnails.remove(feed);
                            Thumbnail.this.detach();
                            tileStatus.get(feed).setText(blockedPreviews.get(feed));
                        }
                    });
                }
            });
            playback.switchFeed(feed);
        }

        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture available) {
            if (output == null) return true;
            SurfaceDecoder.Target previous = output;
            output = null;
            shade.setVisibility(View.VISIBLE);
            ui.border(feedTiles.get(feed), failedFeeds.contains(feed) ? RED : MUTED);
            if (playback != null) playback.close();
            previous.detach();
            if (!retired) {
                // Surface loss without a parent detach requires a fresh tile.
                main.post(() -> {
                    if (thumbnails.get(feed) != this) return;
                    thumbnails.remove(feed);
                    detach();
                    reconcile();
                });
            }
            return false;
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture available, int w, int h) { fit(); }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture available) {
            if (retired || output == null || view.getSurfaceTexture() != available) return;
            if (playbackState.textureUpdated(generation.get(), SystemClock.elapsedRealtime())) {
                recoveryFor(feed).recovered();
                if (shade.getVisibility() != View.INVISIBLE) {
                    shade.setVisibility(View.INVISIBLE);
                    tileState(feed, "receiving", feedTiles.get(feed), view, 0, true);
                }
            }
        }

        private void fit() {
            int[] size = ProductConnection.fit(frame.getWidth(), frame.getHeight(), width, height);
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (size[0] > 0 && size[1] > 0 && (params.width != size[0] || params.height != size[1])) {
                view.setLayoutParams(new FrameLayout.LayoutParams(size[0], size[1], Gravity.CENTER));
            }
        }
    }

    private void fitVideo() {
        if (textureView == null) return;
        int[] size = ProductConnection.fit(video.getWidth(), video.getHeight(), frameWidth, frameHeight);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) textureView.getLayoutParams();
        if (size[0] > 0 && size[1] > 0 && (params.width != size[0] || params.height != size[1])) {
            textureView.setLayoutParams(new FrameLayout.LayoutParams(size[0], size[1], Gravity.CENTER));
        }
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture destroyed) {
        if (ownedTextures.remove(destroyed) == null) return true;
        if (texture == destroyed) stopAttempt();
        return false;
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture current, int width, int height) { }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture current) {
        if (current != texture || target == null) return;
        String feed = activePrimaryFeed;
        if (feed == null) return;
        long generation = feedGeneration.get(feed).get();
        if (!feedPlayback.get(feed).textureUpdated(generation, SystemClock.elapsedRealtime())) return;
        recoveryFor(feed).recovered();
        if ("receiving".equals(primaryState) && cover != null && cover.getVisibility() == View.INVISIBLE) return;
        // Only a fresh presentation for this surface ends address recovery.
        // Decoder output alone may never reach the visible texture.
        endpointRecovery.onFrame();
        tileState(feed, "receiving", video, textureView, 0, true);
        if (cover != null) cover.setVisibility(View.INVISIBLE);
        primaryState = "receiving";
        status.setText(primaryReceivingStatus());
        refreshPrimary();
        if (liveThumbnails) {
            thumbnailStartup.primaryReady();
            main.post(this::reconcile);
        }
    }

    private void showSettings() {
        if (settings != null) return;
        dismissEnrollment();
        FrameLayout backdrop = new FrameLayout(this);
        settings = backdrop;
        backdrop.setBackgroundColor(0xe0000000);
        backdrop.setClickable(true);
        LinearLayout body = ui.column();
        int pad = ui.px(26);
        body.setPadding(pad, pad, pad, pad);
        body.setBackground(ui.surface(PANEL, 32, BORDER));
        LinearLayout heading = new LinearLayout(this);
        ui.half(heading, ui.text("Settings", 34, WHITE, true));
        Button done = ui.button("Done", false);
        done.setOnClickListener(v -> closeSettings());
        ui.half(heading, done);
        body.addView(heading);
        boolean saved = config != null;
        String label = saved ? "Mirror · " + config.deviceId.substring(0, 4) : "No paired device";
        ui.row(body, ui.text(label, 21, MUTED, false));
        Button connection = ui.button(!saved ? "Connection: Pair" :
                disconnected ? "Connection: Connect" : "Connection: Disconnect", false);
        connection.setOnClickListener(v -> {
            closeSettings();
            if (config == null) { beginSearch(); return; }
            disconnected = !disconnected;
            status.setText(disconnected ? "Disconnected" : "Connecting");
            reconcile();
        });
        ui.row(body, connection);
        Button multi = ui.button(liveThumbnails ? "Multiview: On" : "Multiview: Off", liveThumbnails);
        multi.setOnClickListener(v -> {
            closeSettings();
            setLiveThumbnails(!liveThumbnails);
        });
        ui.row(body, multi);
        Button pair = ui.button("Pair another device", false);
        pair.setOnClickListener(v -> { closeSettings(); beginSearch(); });
        ui.row(body, pair);
        Button forget = ui.button("Forget device", false);
        forget.setEnabled(saved || disconnected);
        forget.setOnClickListener(v -> {
            closeSettings();
            MiciUi.Sheet confirmation = ui.new Sheet("Forget device?", "Forget", 740);
            ui.row(confirmation.body, ui.text("Remove this connection from the viewer.", 22, MUTED, false));
            confirmation.confirm.setOnClickListener(action -> {
                disconnected = true;
                detachVideo();
                config = null;
                selected = "ui";
                credentialVault.forget();
                getSharedPreferences("viewer_settings", MODE_PRIVATE).edit().remove("host").remove("port").apply();
                status.setText("Disconnected");
                refreshPrimary();
                refreshFeedTiles();
                placeSecondaryCards();
                confirmation.dismiss();
            });
            enrollmentDialog = confirmation;
            confirmation.show();
        });
        ui.row(body, forget);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(body);
        backdrop.addView(scroll, new FrameLayout.LayoutParams(
                Math.min(ui.px(740), screen.getWidth() - 2 * pad), -2, Gravity.CENTER));
        screen.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
    }

    private void closeSettings() {
        if (settings != null) screen.removeView(settings);
        settings = null;
    }

    @Override public void onBackPressed() {
        if (settings != null) closeSettings();
        else super.onBackPressed();
    }

    private void dismissEnrollment() {
        searching = false;
        ++searchEpoch;
        main.removeCallbacks(retryDiscovery);
        discoveryLifecycle.cancelActive();
        Dialog previous = enrollmentDialog;
        enrollmentDialog = null;
        if (previous != null) previous.dismiss();
    }

    private void beginSearch() {
        dismissEnrollment();
        searching = true;
        detachVideo();
        search(null);
    }

    private void search(Discovery.NetworkRoute chosen) {
        if (!searching || destroyed || !resumed) return;
        status.setText("Searching for Mirror…");
        DiscoveryLifecycle.Attempt attempt = discoveryLifecycle.begin();
        try {
            discoveryWorker.execute(() -> {
                try {
                    List<Discovery.NetworkRoute> routes = Discovery.eligibleRoutes();
                    if (routes.isEmpty()) throw new IOException();
                    if (chosen == null && routes.size() > 1) {
                        main.post(() -> {
                            if (discoveryLifecycle.complete(attempt)) {
                                choose("Choose network", routes, this::search);
                            }
                        });
                        return;
                    }
                    Discovery.NetworkRoute route = chosen == null ? routes.get(0) : chosen;
                    List<Discovery.Result> found = Discovery.discoverAll(route, attempt.cancellation);
                    if (found.isEmpty()) throw new IOException();
                    main.post(() -> {
                        if (!discoveryLifecycle.complete(attempt)) return;
                        if (found.size() == 1) showPin(route, found.get(0));
                        else choose("Choose Mirror", found, result -> showPin(route, result));
                    });
                } catch (IOException | RuntimeException unavailable) {
                    main.post(() -> {
                        if (discoveryLifecycle.complete(attempt)) main.postDelayed(retryDiscovery, 2400);
                    });
                }
            });
        } catch (RejectedExecutionException busy) {
            if (discoveryLifecycle.complete(attempt)) main.postDelayed(retryDiscovery, 2400);
        }
    }

    private interface Selection<T> { void select(T value); }

    private <T> void choose(String title, List<T> options, Selection<T> action) {
        MiciUi.Sheet sheet = ui.new Sheet(title, null, 740);
        for (T choice : options) {
            String hint = choice instanceof Discovery.Result ? ((Discovery.Result) choice).host
                    : ((Discovery.NetworkRoute) choice).localAddress();
            Button row = ui.button("Mirror · " + hint, false);
            row.setOnClickListener(v -> { sheet.dismiss(); action.select(choice); });
            ui.row(sheet.body, row);
        }
        present(sheet);
    }

    private void present(MiciUi.Sheet sheet) {
        enrollmentDialog = sheet;
        sheet.setOnCancelListener(ignored -> {
            dismissEnrollment();
            if (config == null || disconnected) status.setText("Open Settings to pair");
            reconcile();
        });
        sheet.show();
    }

    private void showPin(Discovery.NetworkRoute route, Discovery.Result sender) {
        final int attempt = searchEpoch;
        try {
            pairingWorker.execute(() -> {
                try {
                    String pem = LanPairingClient.certificatePem(
                            LanPairingClient.fetchSenderCertificate(sender.host, sender.port, route));
                    main.post(() -> {
                        if (attempt == searchEpoch && resumed && searching) keypad(route, sender, pem, attempt);
                    });
                } catch (Exception unavailable) {
                    main.post(() -> {
                        if (attempt == searchEpoch && resumed && searching) main.postDelayed(retryDiscovery, 2400);
                    });
                }
            });
        } catch (RejectedExecutionException busy) {
            main.postDelayed(retryDiscovery, 2400);
        }
    }

    private void keypad(Discovery.NetworkRoute route, Discovery.Result sender, String pem, int attempt) {
        MiciUi.Sheet dialog = ui.new Sheet("Pair device", "Pair and connect", 820);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        TextView hint = ui.text("On comma four, choose Mirror → pair device", 21, MUTED, false);
        ui.row(dialog.body, hint);
        LinearLayout slots = new LinearLayout(this);
        TextView[] marks = new TextView[4];
        for (int i = 0; i < marks.length; i++) {
            marks[i] = ui.text("—", 32, WHITE, true);
            marks[i].setGravity(Gravity.CENTER);
            marks[i].setBackground(ui.surface(INK, 18, BORDER));
            ui.half(slots, marks[i]);
            marks[i].getLayoutParams().height = ui.px(60);
        }
        ui.row(dialog.body, slots);
        StringBuilder digits = new StringBuilder(4);
        Runnable update = () -> {
            for (int i = 0; i < 4; i++) marks[i].setText(i < digits.length() ? "●" : "—");
            dialog.confirm.setEnabled(digits.length() == 4);
        };
        update.run();
        for (int row = 0; row < 4; row++) {
            LinearLayout keys = new LinearLayout(this);
            for (int col = 0; col < 3; col++) {
                int key = row * 3 + col + 1;
                String title = key == 10 ? "Clear" : key == 11 ? "0" : key == 12 ? "Delete" : String.valueOf(key);
                Button button = ui.button(title, false);
                button.setOnClickListener(v -> {
                    if (!dialog.cancel.isEnabled()) return;
                    if (key == 10) digits.setLength(0);
                    else if (key == 12) digits.setLength(Math.max(0, digits.length() - 1));
                    else if (digits.length() < 4) digits.append(title);
                    update.run();
                });
                ui.half(keys, button);
            }
            ui.row(dialog.body, keys);
        }
        dialog.confirm.setOnClickListener(v -> {
            if (digits.length() != 4) return;
            String pin = digits.toString();
            digits.setLength(0);
            update.run();
            dialog.cancel.setEnabled(false);
            dialog.setCancelable(false);
            hint.setText("Pairing…");
            try {
                pairingWorker.execute(() -> {
                    try {
                        String host = sender.host, port = Integer.toString(sender.port);
                        LanPairingClient.Result result = new LanPairingClient(
                                ProductConnection.pairingEndpoint(host, port),
                                ProductConnection.trustStore(pem, host), route).pair(pin);
                        ProductConnection paired = new ProductConnection(host, port, result.credential,
                                pem, result.deviceId, route.interfaceName());
                        main.post(() -> {
                            if (attempt != searchEpoch || enrollmentDialog != dialog || !resumed) return;
                            credentialVault.save(paired);
                            config = paired;
                            disconnected = false;
                            selected = "ui";
                            dismissEnrollment();
                            refreshFeedTiles();
                            placeSecondaryCards();
                            status.setText("Connecting");
                            reconcile();
                        });
                    } catch (LanPairingClient.PairingRejectedException rejected) {
                        main.post(() -> {
                            if (attempt != searchEpoch || enrollmentDialog != dialog) return;
                            hint.setTextColor(AMBER);
                            hint.setText("PIN rejected or expired");
                            dialog.cancel.setEnabled(true);
                            dialog.setCancelable(true);
                        });
                    } catch (Exception unavailable) {
                        main.post(() -> {
                            if (attempt != searchEpoch || enrollmentDialog != dialog) return;
                            dialog.dismiss();
                            status.setText("Sender unavailable · searching again");
                            main.postDelayed(retryDiscovery, 2000);
                        });
                    }
                });
            } catch (RejectedExecutionException busy) {
                dialog.cancel.setEnabled(true);
                dialog.setCancelable(true);
                hint.setText("Try again");
            }
        });
        present(dialog);
    }

    private static boolean fault(String state) {
        return "stale".equals(state) || "reconnecting".equals(state) || "feed_unavailable".equals(state)
                || "trust_failed".equals(state) || "authentication_failed".equals(state);
    }
}
