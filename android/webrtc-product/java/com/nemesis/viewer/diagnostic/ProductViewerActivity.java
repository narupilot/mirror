package com.nemesis.viewer.diagnostic;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import static com.nemesis.viewer.diagnostic.MiciUi.*;
import android.graphics.Color;

import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import android.widget.TextView;
import com.nemesis.viewer.Discovery;
import com.nemesis.viewer.FeedPlaybackState;
import com.nemesis.viewer.LanOfferClient;
import com.nemesis.viewer.LanPairingClient;
import com.nemesis.viewer.ViewerSession;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URL;
import java.security.cert.Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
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
    private static final int REQUEST_ENROLLMENT_FILE = 7401;
    private static final Set<String> LOCAL_DOCUMENT_PROVIDERS = new HashSet<String>(Arrays.asList(
            "com.android.externalstorage.documents", "com.android.providers.media.documents",
            "com.android.providers.downloads.documents"));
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
    private Dialog discoveryRouteDialog;
    private EditText enrollmentHostField;
    private EditText enrollmentPortField;
    private EditText enrollmentCertificateField;
    private TextView enrollmentImportStatus;
    private TextView enrollmentCertificateStatus;
    private boolean awaitingEnrollmentFile;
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
    private boolean driverPreview;
    private boolean multiviewSupported;
    private String pendingPrimaryFeed;
    private ProductPaneGeometry.Layout paneLayout;
    private View multiviewButton;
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
    private MiciUi.Badge railStatus;
    private TextView welcome;
    private View connectionIcon;
    private View privacyIcon;
    private Button mainAction;
    private View mainMessage;
    private MiciUi.Badge liveBadge;
    private final Map<String, MiciUi.Badge> badges = new HashMap<>();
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
        addIconButton(CAMERA, "Choose primary feed", this::showFeedPicker).setActivated(true);
        multiviewButton = addIconButton(GRID, "Enable live road thumbnails",
                () -> setLiveThumbnails(!liveThumbnails));
        addIconButton(SETTINGS, "Connection settings", this::showSettings);
        rail.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
        railStatus = ui.new Badge("Offline", true);
        railStatus.setGravity(Gravity.CENTER);
        railStatus.setSingleLine();
        railStatus.setPadding(0, 0, 0, ui.px(18));
        rail.addView(railStatus, new LinearLayout.LayoutParams(-1, -2));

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
        mainAction = ui.button("Connection settings", true);
        mainAction.setOnClickListener(v -> {
            if ("permission_denied".equals(primaryState) || "feed_unavailable".equals(primaryState)) {
                showFeedPicker();
            } else {
                showSettings();
            }
        });
        mainAction.setMinWidth(ui.px(322));
        message.addView(mainAction, new LinearLayout.LayoutParams(-2, -2));
        video.addView(message, new FrameLayout.LayoutParams(-1, -1));
        liveBadge = ui.new Badge("LIVE");
        liveBadge.tone(GREEN);
        liveBadge.setVisibility(View.GONE);
        ui.badge(video, liveBadge, true);
        video.addOnLayoutChangeListener((view, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) -> fitVideo());
        screen.addView(video, new FrameLayout.LayoutParams(1, 1, Gravity.LEFT | Gravity.TOP));
        screen.addView(secondaryPane, new FrameLayout.LayoutParams(-1, -1));
        screen.addOnLayoutChangeListener((view, left, top, right, bottom,
                                          oldLeft, oldTop, oldRight, oldBottom) -> applyPaneLayout());
        refreshFeedTiles();
        setContentView(screen);
        credentialVault = new ViewerCredentialVault(this);
        try {
            ViewerCredentialVault.Record saved = credentialVault.load();
            if (saved != null) config = new ProductConnection(saved.host, saved.port, saved.credential,
                    saved.certificatePem, saved.deviceId, saved.routeInterface);
        } catch (Exception unavailable) {
            // Do not log enrollment data or secrets. Re-pairing remains explicit in Settings.
            status.setText("Saved viewer authorization unavailable");
        }
        if (config != null) status.setText("Connecting");
        refreshPrimary();
    }

    private void refreshPrimary() {
        boolean live = cover != null && cover.getVisibility() == View.INVISIBLE;
        boolean switching = pendingPrimaryFeed != null;
        mainMessage.setVisibility(live ? View.GONE : View.VISIBLE);
        liveBadge.setVisibility(live ? View.VISIBLE : View.GONE);
        if (live) {
            liveBadge.setText(switching ? "Preparing " + FeedSelectorModel.title(pendingPrimaryFeed) : "LIVE");
            liveBadge.tone(switching ? AMBER : GREEN);
        }
        boolean denied = "permission_denied".equals(primaryState);
        boolean unavailable = "feed_unavailable".equals(primaryState);
        boolean rejected = denied || "authentication_failed".equals(primaryState) || "trust_failed".equals(primaryState);
        railStatus.setText(live ? "Live" : rejected ? "Locked" : config == null ? "Offline" : "Waiting");
        railStatus.tone(live ? GREEN : rejected || unavailable ? AMBER : MUTED);
        if (live) return;
        connectionIcon.setVisibility(rejected ? View.GONE : View.VISIBLE);
        privacyIcon.setVisibility(rejected ? View.VISIBLE : View.GONE);
        status.setTextColor(rejected || unavailable ? AMBER : MUTED);
        mainAction.setText(denied || unavailable ? "Choose primary feed" : "Connection settings");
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
        badges.put(feed, title);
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
        boolean showLabel = next.multiviewSupported && next.rail.width >= ui.px(114) && height >= dp(48) * 4 + ui.px(96);
        int available = height - ui.px(52) - (showLabel ? ui.px(44) : 0);
        int buttonHeight = Math.min(Math.max(dp(48), ui.px(98)), Math.max(1, available / 4));
        for (int i = 0; i < 4; i++) {
            View button = rail.getChildAt(i);
            ViewGroup.LayoutParams lp = button.getLayoutParams();
            if (lp.height != buttonHeight) {
                lp.height = buttonHeight;
                button.setLayoutParams(lp);
            }
        }
        railStatus.setVisibility(showLabel ? View.VISIBLE : View.GONE);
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
            item.getValue().setText("driver".equals(feed) ? "Consent required" : "Tap to view");
            FrameLayout tile = feedTiles.get(feed);
            tile.setContentDescription(FeedSelectorModel.title(feed) + ", " + state);
            tile.setVisibility(multiviewSupported && !feed.equals(selected) ? View.VISIBLE : View.GONE);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void showFeedPicker() {
        MiciUi.Sheet sheet = ui.new Sheet("Primary feed", null, 740);
        for (String feed : FeedSelectorModel.FEEDS) {
            Button choice = ui.button(FeedSelectorModel.title(feed)
                    + (selected.equals(feed) ? "   ·   Selected" : ""), selected.equals(feed));
            choice.setOnClickListener(v -> {
                select(feed);
                sheet.dismiss();
            });
            ui.row(sheet.body, choice);
        }
        ui.row(sheet.body, ui.text("Driver requires permission and local consent on the sender.", 19, MUTED, false));
        Button driver = ui.button(driverPreview ? "Stop driver preview" : "Start driver preview", false);
        driver.setOnClickListener(v -> {
            setDriverPreview(!driverPreview);
            sheet.dismiss();
        });
        ui.row(sheet.body, driver);
        sheet.show();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        reconcile();
        main.removeCallbacks(playbackFreshness);
        main.post(playbackFreshness);
    }

    @Override protected void onPause() {
        resumed = false;
        endpointRecovery.cancel();
        main.removeCallbacks(playbackFreshness);
        // ACTION_OPEN_DOCUMENT temporarily backgrounds this Activity.
        if (!awaitingEnrollmentFile) dismissEnrollment();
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

    private void setDriverPreview(boolean enabled) {
        driverPreview = enabled;
        Thumbnail previous = thumbnails.remove("driver");
        if (previous != null) previous.detach();
        recoveryFor("driver").recovered();
        if (enabled && !liveThumbnails) setLiveThumbnails(true);
        else reconcile();
    }

    // Sender authorization and source availability govern each requested feed.
    private void setLiveThumbnails(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("UI thread required");
        if (liveThumbnails == enabled) return;
        liveThumbnails = enabled;
        multiviewButton.setContentDescription(enabled ? "Disable live road thumbnails" : "Enable live road thumbnails");
        multiviewButton.setActivated(enabled);
        multiviewButton.invalidate();
        if (enabled && !multiviewSupported) {
            status.setText("Multiview unavailable at this size");
            return;
        }
        if (!enabled) {
            driverPreview = false;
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
        return !destroyed && resumed && hasWindowFocus() && config != null
                && video.getWindowVisibility() == View.VISIBLE && video.isShown();
    }

    private void checkPlaybackFreshness() {
        if (!resumed || destroyed) return;
        long now = SystemClock.elapsedRealtime();
        boolean restartPrimary = false;
        if (activePrimaryFeed != null && target != null) {
            FeedPlaybackState.Snapshot snapshot = feedPlayback.get(activePrimaryFeed).snapshot(
                    now, FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
            if (snapshot.status == FeedPlaybackState.Status.STALE) {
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
            cover.setBackgroundColor(INK);
            video.addView(textureView, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            video.addView(cover, 1, new FrameLayout.LayoutParams(-1, -1));
        }
        if (textureView.isAvailable()) startPrimary(textureView.getSurfaceTexture());
        if (target == null || !liveThumbnails || !multiviewSupported || !thumbnailStartup.admitsThumbnails()) return;
        for (String feed : ThumbnailPlan.subscriptions(selected, true, driverPreview)) {
            if (feed.equals(selected) || feed.equals(pendingPrimaryFeed)
                    || thumbnails.containsKey(feed)) continue;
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
        detachThumbnails();
        detachPrimary();
    }

    private void detachThumbnails() {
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
                main.post(() -> {
                    if (target == current && session == owner[0]) endpointRecovery.onFrame();
                });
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
                } else if ("trust_failed".equals(state) || "authentication_failed".equals(state)
                        || "permission_denied".equals(state) || "feed_unavailable".equals(state)) {
                    if ("driver".equals(feed) && "permission_denied".equals(state)) playback.revokeAuthorization();
                    else playback.closeTrack(generation);
                }
                final long callbackGeneration = generation;
                runOnUiThread(() -> {
                    if (target != current || feedGeneration.get(feed).get() != callbackGeneration) return;
                    FeedPlaybackState.Snapshot snapshot = playback.snapshot(
                            SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                    boolean textureUpdated = snapshot.textureUpdates > 0;
                    if ("receiving".equals(state)) {
                        primaryState = textureUpdated ? "receiving" : "waiting_texture";
                    } else {
                        primaryState = state;
                    }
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
                    credentialVault.save(suggestion.host, Integer.toString(suggestion.port),
                            enrolled.certificatePem, enrolled.deviceId, enrolled.bearer, routeInterface);
                } catch (Exception rejected) {
                    failure = "Could not save the approved address; the previous enrollment remains active";
                }
                final ProductConnection result = updated;
                final String error = failure;
                main.post(() -> {
                    if (destroyed || config != enrolled) return;
                    if (result == null) {
                        status.setText(error == null ? "Address update failed" : error);
                        return;
                    }
                    config = result;
                    getSharedPreferences("viewer_settings", MODE_PRIVATE).edit()
                            .putString("host", result.host).putString("port", result.port).apply();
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
            shade.setBackgroundColor(INK);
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
            badges.get(feed).tone(MUTED);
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
                    } else if ("trust_failed".equals(state) || "authentication_failed".equals(state)
                            || "permission_denied".equals(state) || "feed_unavailable".equals(state)) {
                        if ("driver".equals(id) && "permission_denied".equals(state)) playbackState.revokeAuthorization();
                        else playbackState.closeTrack(generation.get());
                    }
                    main.post(() -> {
                        if (retired || output != current) return;
                        FeedPlaybackState.Snapshot snapshot = playbackState.snapshot(
                                SystemClock.elapsedRealtime(), FeedPlaybackState.DEFAULT_STALE_AFTER_MS);
                        boolean live = "receiving".equals(state) && snapshot.textureUpdates > 0;
                        shade.setVisibility(live ? View.INVISIBLE : View.VISIBLE);
                        badges.get(feed).tone(live ? GREEN : "connecting".equals(state) ? MUTED : AMBER);
                        shade.setText("connecting".equals(state) ? "Connecting" :
                                "receiving".equals(state) ? "Waiting for video" :
                                "permission_denied".equals(state) ? ("driver".equals(id) ? "Consent required"
                                        : "Access denied in MICI") :
                                        "feed_unavailable".equals(state) ? "Unavailable · retrying" :
                                                "Preview unavailable");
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
            badges.get(feed).tone(MUTED);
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
                shade.setVisibility(View.INVISIBLE);
                badges.get(feed).tone(GREEN);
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
        if (cover != null) cover.setVisibility(View.INVISIBLE);
        primaryState = "receiving";
        status.setText(primaryReceivingStatus());
        refreshPrimary();
        if (liveThumbnails) {
            thumbnailStartup.primaryReady();
            reconcile();
        }
    }

    private void showSettings() {
        if (enrollmentDialog != null) return;
        SharedPreferences stored = getSharedPreferences("viewer_settings", MODE_PRIVATE);
        MiciUi.Sheet dialog = ui.new Sheet("Connection settings", "Pair and connect", 1330);
        boolean wide = screen.getWidth() >= ui.px(1060);
        LinearLayout identity = ui.column();
        LinearLayout network = ui.column();
        if (wide) {
            LinearLayout columns = new LinearLayout(this);
            ui.half(columns, identity);
            ui.half(columns, network);
            identity.setPadding(0, 0, ui.px(12), 0);
            network.setPadding(ui.px(12), 0, 0, 0);
            ui.row(dialog.body, columns);
        } else {
            ui.row(dialog.body, identity);
            ui.row(dialog.body, network);
        }
        ui.row(identity, ui.text("01    Sender certificate", 24, GREEN, true));
        enrollmentCertificateStatus = ui.text(config == null
                ? "Choose viewer-enrollment.json from local storage."
                : "Saved sender certificate ready.", 20, MUTED, false);
        ui.row(identity, enrollmentCertificateStatus);
        Button importEnrollment = ui.button("Choose local enrollment file", false);
        ui.row(identity, importEnrollment);
        Button manualCertificate = ui.button("Enter certificate manually", false);
        ui.row(identity, manualCertificate);
        EditText certificate = ui.field("Sender certificate (PEM)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        certificate.setVisibility(View.GONE);
        ui.row(identity, certificate);
        enrollmentCertificateField = certificate;
        if (config != null) certificate.setText(config.certificatePem);
        enrollmentImportStatus = ui.text("Only use a file from your own sender.", 19, MUTED, false);
        ui.row(identity, enrollmentImportStatus);

        ui.row(network, ui.text("02    Local network", 24, GREEN, true));
        LinearLayout endpoint = new LinearLayout(this);
        EditText host = ui.field("Sender IPv4", InputType.TYPE_CLASS_PHONE);
        host.setText(stored.getString("host", ""));
        EditText port = ui.field("HTTPS port", InputType.TYPE_CLASS_NUMBER);
        port.setText(stored.getString("port", "8769"));
        enrollmentHostField = host;
        enrollmentPortField = port;
        endpoint.addView(host, new LinearLayout.LayoutParams(0, -2, 2));
        ui.half(endpoint, port);
        ui.row(network, endpoint);
        Button discover = ui.button("Discover on local network", false);
        ui.row(network, discover);
        Button useSuggestion = ui.button("Use suggested address", true);
        useSuggestion.setVisibility(View.GONE);
        ui.row(network, useSuggestion);
        TextView discoveryStatus = ui.text("Discovery suggests an address only.", 19, MUTED, false);
        ui.row(network, discoveryStatus);
        ui.row(network, ui.text("03    PIN from MICI", 24, GREEN, true));
        EditText pin = ui.field("One-time PIN (XXXX-XXXX)",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(9)});
        ui.row(network, pin);
        ui.row(network, ui.text("On the sender, open Mirror and choose Gen5W enrollment.", 19, MUTED, false));
        TextView pairingStatus = ui.text("", 20, AMBER, false);
        pairingStatus.setGravity(Gravity.CENTER);
        dialog.notice(pairingStatus);
        final String[] enrolledRouteInterface = new String[]{""};
        final Discovery.NetworkRoute[] selectedPairingRoute = new Discovery.NetworkRoute[]{null};
        enrollmentDialog = dialog;
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(ignored -> {
            if (enrollmentDialog == dialog) dismissEnrollment();
        });
        dialog.show();
        importEnrollment.setOnClickListener(view -> openEnrollmentFilePicker());
        manualCertificate.setOnClickListener(view -> {
            certificate.setMinLines(3);
            certificate.setVisibility(View.VISIBLE);
            manualCertificate.setVisibility(View.GONE);
            enrollmentCertificateStatus.setText("Paste the PEM certificate from your sender.");
        });
        discover.setOnClickListener(view -> {
            useSuggestion.setVisibility(View.GONE);
            runDiscovery(dialog, discover, discoveryStatus, "Listing eligible local IPv4 routes…",
                    attempt -> Discovery.eligibleRoutes(), routes -> {
                        if (routes.isEmpty()) {
                            discoveryStatus.setText("No eligible private route. Enter the sender address manually.");
                            return;
                        }
                        DiscoveryResult<Discovery.NetworkRoute> searchRoute = route -> {
                            runDiscovery(dialog, discover, discoveryStatus, "Looking for a sender on " + route + "…",
                                    attempt -> Discovery.discover(route, attempt.cancellation), found -> {
                                        if (found == null) {
                                            discoveryStatus.setText("No WebRTC sender replied on this route. " +
                                                    "Check that the WebRTC service is running or enter the HTTPS address manually.");
                                            return;
                                        }
                                        discoveryStatus.setText("Suggested HTTPS address: " + found.host + ":" + found.port);
                                        useSuggestion.setOnClickListener(apply -> {
                                            host.setText(found.host);
                                            port.setText(Integer.toString(found.port));
                                            enrolledRouteInterface[0] = route.interfaceName();
                                            selectedPairingRoute[0] = route;
                                            useSuggestion.setVisibility(View.GONE);
                                            discoveryStatus.setText("Verify the sender certificate and credential before connecting.");
                                        });
                                        useSuggestion.setVisibility(View.VISIBLE);
                                    });
                        };
                        if (routes.size() == 1) {
                            // Tapping Discover authorizes a probe on the sole eligible route.
                            // A UDP reply still never sets the endpoint or starts enrollment.
                            searchRoute.use(routes.get(0));
                        } else {
                            discoveryStatus.setText("Choose one local route to search.");
                            chooseDiscoveryRoute(routes, discoveryStatus, searchRoute);
                        }
                    });
        });
        dialog.confirm.setOnClickListener(view -> {
            String address = host.getText().toString().trim();
            String portText = port.getText().toString().trim();
            String pem = certificate.getText().toString().trim();
            final String normalizedPin;
            final java.security.KeyStore trust;
            try {
                normalizedPin = LanPairingClient.normalizePin(pin.getText().toString().trim());
                // Validate address and enrolled TLS trust before sending the one-time code.
                ProductConnection.endpoint(address, portText);
                trust = ProductConnection.trustStoreForEnrollment(pem, address);
            } catch (Exception rejected) {
                pairingStatus.setTextColor(AMBER);
                pairingStatus.setText(rejected.getMessage() != null && rejected.getMessage().contains("PIN")
                        ? "Enter the eight digits shown in MICI." : "Check the private address and sender certificate.");
                return;
            }
            pin.setText("");
            dialog.setCancelable(false);
            dialog.confirm.setEnabled(false);
            dialog.cancel.setEnabled(false);
            pairingStatus.setTextColor(GREEN);
            pairingStatus.setText("Pairing over verified HTTPS…");
            final String routeInterfaceAtClick = enrolledRouteInterface[0];
            final Discovery.NetworkRoute routeAtClick = selectedPairingRoute[0];
            try {
                pairingWorker.execute(() -> {
                    ProductConnection enrolled = null;
                    String error = null;
                    try {
                        String routeInterface = routeInterfaceAtClick;
                        Discovery.NetworkRoute pairingRoute;
                        try {
                            // Bind the PIN exchange to the exact route chosen during discovery, or
                            // resolve one unambiguous route for a manually entered private address.
                            pairingRoute = Discovery.routeForHost(address,
                                    routeInterface.isEmpty() ? null : routeInterface);
                            if (routeAtClick != null && !routeAtClick.sameRoute(pairingRoute)) {
                                throw new IOException("Selected route changed before pairing");
                            }
                            if (routeAtClick != null) pairingRoute = routeAtClick;
                            routeInterface = pairingRoute.interfaceName();
                        } catch (IOException | SecurityException noEligibleRoute) {
                            error = "Select an active private route that contains the sender address";
                            throw new PairingRouteException();
                        }
                        if (routeInterface.isEmpty()) {
                            error = "Select an active private route that contains the sender address";
                            throw new PairingRouteException();
                        }
                        LanPairingClient.Result paired = new LanPairingClient(
                                ProductConnection.pairingEndpoint(address, portText), trust, pairingRoute)
                                .pair(normalizedPin);
                        credentialVault.save(address, portText, pem, paired.deviceId, paired.credential,
                                routeInterface);
                        enrolled = new ProductConnection(address, portText, paired.credential, pem,
                                paired.deviceId, routeInterface);
                    } catch (LanPairingClient.PairingRejectedException rejected) {
                        error = rejected.status == 401 ? "PIN expired, already used, or rejected" :
                                "Sender rejected pairing";
                    } catch (PairingRouteException rejected) {
                        // The route error was prepared without exposing endpoint or enrollment data.
                    } catch (Exception rejected) {
                        error = "Pairing failed; verify the sender address and enrolled certificate";
                    }
                    final ProductConnection result = enrolled;
                    final String failure = error;
                    main.post(() -> {
                        if (destroyed) return;
                        if (result != null) {
                            config = result;
                            driverPreview = false;
                            if ("driver".equals(selected)) selected = "ui";
                            refreshFeedTiles();
                            placeSecondaryCards();
                            stored.edit().putString("host", address).putString("port", portText).apply();
                            detachVideo();
                            dialog.dismiss();
                            reconcile();
                        } else if (!destroyed) {
                            dialog.setCancelable(true);
                            dialog.confirm.setEnabled(true);
                            dialog.cancel.setEnabled(true);
                            pairingStatus.setTextColor(AMBER);
                            pairingStatus.setText(failure == null ? "Pairing failed" : failure);
                        }
                    });
                });
            } catch (RejectedExecutionException busy) {
                dialog.setCancelable(true);
                dialog.confirm.setEnabled(true);
                dialog.cancel.setEnabled(true);
                pairingStatus.setTextColor(AMBER);
                pairingStatus.setText("Pairing is busy; try again");
            }
        });
    }

    private void dismissEnrollment() {
        awaitingEnrollmentFile = false;
        discoveryLifecycle.cancelActive();
        Dialog picker = discoveryRouteDialog;
        discoveryRouteDialog = null;
        if (picker != null) picker.dismiss();
        Dialog enrollment = enrollmentDialog;
        enrollmentDialog = null;
        if (enrollment != null) enrollment.dismiss();
        enrollmentHostField = null;
        enrollmentPortField = null;
        enrollmentCertificateField = null;
        enrollmentImportStatus = null;
        enrollmentCertificateStatus = null;
    }

    private void openEnrollmentFilePicker() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        // SAF providers disagree on JSON MIME types (some expose the export as
        // application/octet-stream). The bounded parser below still accepts
        // only the exact enrollment schema and verifies its certificate/SAN.
        picker.setType("*/*");
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        if (picker.resolveActivity(getPackageManager()) == null) {
            if (enrollmentImportStatus != null) enrollmentImportStatus.setText("Local file picker unavailable. Use a supported local document provider or enter the certificate manually.");
            return;
        }
        awaitingEnrollmentFile = true;
        try {
            startActivityForResult(picker, REQUEST_ENROLLMENT_FILE);
        } catch (ActivityNotFoundException unavailable) {
            awaitingEnrollmentFile = false;
            if (enrollmentImportStatus != null) enrollmentImportStatus.setText("Local file picker unavailable. Use a supported local document provider or enter the certificate manually.");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_ENROLLMENT_FILE) return;
        awaitingEnrollmentFile = false;
        if (resultCode != RESULT_OK || data == null || enrollmentDialog == null) return;
        Uri uri = data.getData();
        if (uri == null || !isLocalEnrollmentDocument(uri)) {
            if (enrollmentImportStatus != null) enrollmentImportStatus.setText("Choose a local file from supported device storage.");
            return;
        }
        final Dialog owner = enrollmentDialog;
        try {
            pairingWorker.execute(() -> {
                ViewerEnrollmentFile.Imported imported = null;
                byte[] content = null;
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IOException("document unavailable");
                    content = readEnrollmentBytes(input);
                    imported = ViewerEnrollmentFile.parse(content);
                } catch (Exception rejected) {
                    // Provider exception text and document contents may include private enrollment data.
                } finally {
                    if (content != null) Arrays.fill(content, (byte) 0);
                }
                final ViewerEnrollmentFile.Imported result = imported;
                main.post(() -> {
                    if (destroyed || enrollmentDialog != owner || !owner.isShowing()) return;
                    if (result == null) {
                        enrollmentImportStatus.setText("Enrollment file is invalid or could not be read.");
                        return;
                    }
                    enrollmentHostField.setText(result.host);
                    enrollmentPortField.setText(Integer.toString(result.port));
                    enrollmentCertificateField.setText(result.certificatePem);
                    enrollmentCertificateStatus.setText("Enrollment certificate loaded for " + result.host + ". Review the address, enter the current MICI PIN, then pair.");
                    enrollmentImportStatus.setText("Loaded for review. Enter the current MICI PIN and tap Pair and connect.");
                });
            });
        } catch (RejectedExecutionException busy) {
            if (enrollmentImportStatus != null) enrollmentImportStatus.setText("Enrollment check is busy; try again shortly.");
        }
    }

    private boolean isLocalEnrollmentDocument(Uri uri) {
        return "content".equals(uri.getScheme()) && LOCAL_DOCUMENT_PROVIDERS.contains(uri.getAuthority());
    }

    private static byte[] readEnrollmentBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > ViewerEnrollmentFile.MAX_BYTES) throw new IOException("document too large");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private void chooseDiscoveryRoute(List<Discovery.NetworkRoute> routes, TextView status,
                                      DiscoveryResult<Discovery.NetworkRoute> selection) {
        MiciUi.Sheet picker = ui.new Sheet("Choose a local route", null, 860);
        for (Discovery.NetworkRoute route : routes) {
            Button option = ui.button(route.toString(), false);
            option.setOnClickListener(view -> {
                picker.dismiss();
                selection.use(route);
            });
            ui.row(picker.body, option);
        }
        discoveryRouteDialog = picker;
        picker.setOnCancelListener(ignored ->
                status.setText("Discovery cancelled. You can enter the address manually."));
        picker.setOnDismissListener(ignored -> {
            if (discoveryRouteDialog == picker) discoveryRouteDialog = null;
        });
        picker.show();
    }

    private interface DiscoveryTask<T> {
        T run(DiscoveryLifecycle.Attempt attempt) throws IOException;
    }

    private static final class PairingRouteException extends Exception { }

    private interface DiscoveryResult<T> {
        void use(T result);
    }

    private <T> void runDiscovery(Dialog owner, Button button, TextView status, String pending,
                                  DiscoveryTask<T> task, DiscoveryResult<T> callback) {
        if (enrollmentDialog != owner || !owner.isShowing()) return;
        button.setEnabled(false);
        status.setText(pending);
        DiscoveryLifecycle.Attempt attempt = discoveryLifecycle.begin();
        try {
            discoveryWorker.execute(() -> {
                T value = null;
                boolean unavailable = false;
                try {
                    value = task.run(attempt);
                } catch (IOException | SecurityException failed) {
                    unavailable = true;
                }
                T result = value;
                boolean failed = unavailable;
                runOnUiThread(() -> {
                    if (!discoveryLifecycle.complete(attempt) || enrollmentDialog != owner ||
                            !owner.isShowing() || isFinishing() || isDestroyed()) return;
                    button.setEnabled(true);
                    if (failed) status.setText("Discovery route unavailable. Choose it again or enter the address manually.");
                    else callback.use(result);
                });
            });
        } catch (RejectedExecutionException busy) {
            discoveryLifecycle.cancelActive();
            button.setEnabled(true);
            status.setText("Discovery is busy. Try again or enter the address manually.");
        }
    }

}
