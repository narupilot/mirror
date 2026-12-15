package com.nemesis.viewer.diagnostic;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.nemesis.viewer.MainActivity;
import com.nemesis.viewer.ViewerSession;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.Map;
import org.json.JSONObject;

/** Isolated API 19 exercise of the maintained product Activity and its real controls. */
public final class ProductUiInstrumentation extends Instrumentation {
    private MainActivity activity;
    private boolean simultaneousMode;
    private boolean screenshots;
    private volatile String phase = "provisioning";

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        simultaneousMode = arguments != null && "true".equals(arguments.getString("simultaneous"));
        screenshots = simultaneousMode && "true".equals(arguments.getString("screenshots"));
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            Bundle report = new Bundle();
            StringBuilder frames = new StringBuilder();
            for (Throwable cause = failure; cause != null && frames.length() < 2048; cause = cause.getCause()) {
                frames.append(cause.getClass().getSimpleName()).append(" ");
                for (StackTraceElement frame : cause.getStackTrace()) {
                    if (frames.length() < 2048) frames.append(frame).append(" ");
                }
            }
            report.putString("stage", phase);
            report.putString("frames", frames.toString());
            sendStatus(0, report);
            previous.uncaughtException(thread, failure);
        });
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        try {
            JSONObject fixture = readFixture();
            phase = "first launch";
            activity = (MainActivity) startActivitySync(new Intent(getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            await(() -> activity.hasWindowFocus() || dialogLabel("Pair and connect") != null, 5000);
            assertFullscreen("launch", null);
            if (screenshots) {
                capture("discovery", true);
            }
            phase = "automatic discovery and PIN dialog";
            await(() -> dialogLabel("Pair and connect") != null, 20000);
            onMain(() -> {
                require(field("textureView") == null && field("config") == null);
                require("ui".equals(selected()) && !Boolean.TRUE.equals(field("liveThumbnails")));
                require(thumbnails().isEmpty() && dialogLabel("0") != null && dialogLabel("9") != null);
                dumpDiagnostics("first-launch");
                return null;
            });
            assertFullscreen("pairing", "Pair and connect");
            capture("pairing", true);
            phase = "wrong one-time PIN";
            enterPin(fixture.getString("wrong_pairing_pin"));
            await(() -> dialogContains("PIN rejected or expired")
                    && field("config") == null && !decodedPixels(), 12000);

            phase = "authenticated playback";
            enterPin(fixture.getString("pairing_pin"));
            await(() -> showingDecodedVideo() && primaryBorder() == MiciUi.GREEN, 18000);
            assertFullscreen("playback", null);
            capture("main-video", false);
            onMain(() -> { dumpDiagnostics("ui-live"); return null; });

            phase = "owner disables mirroring";
            signalAndWait("sharing-off");
            await(() -> "Mirroring off".equals(state()) && covered()
                    && primaryBorder() == MiciUi.MUTED, 15000);
            capture("mirroring-off", false);
            phase = "owner reenables mirroring and viewer reconnects";
            signalAndWait("sharing-on");
            openSettings();
            onMain(() -> { require(dialogLabel("Connection: Disconnect").performClick()); return null; });
            openSettings();
            onMain(() -> { require(dialogLabel("Connection: Connect").performClick()); return null; });
            await(this::showingDecodedVideo, 18000);

            phase = "stale video";
            signal("lan-pause");
            await(() -> "Reconnecting".equals(state()) && covered()
                    && primaryBorder() == MiciUi.RED, 10000);
            capture("disconnected", false);

            phase = "authenticated recovery";
            signal("lan-resume");
            await(this::showingDecodedVideo, 18000);

            phase = "focus change to Wide feed";
            Object uiSurface = onMain(() -> field("texture"));
            onMain(() -> {
                require(field("texture") != null);
                dumpDiagnostics("before-wide-switch");
                require(feedTile("wide").performClick());
                require("wide".equals(field("selected")) && covered());
                dumpDiagnostics("after-wide-switch");
                return null;
            });
            await(() -> showingColor(1), 18000);
            onMain(() -> {
                require(field("texture") != null && field("texture") != uiSurface && field("textureView") != null);
                return null;
            });
            dumpAfterUiThread("after-wide-frame");
            phase = "focus change to Narrow feed";
            Object wideSurface = onMain(() -> field("texture"));
            onMain(() -> {
                require(field("texture") != null);
                dumpDiagnostics("before-narrow-switch");
                require(feedTile("narrow").performClick());
                require("narrow".equals(field("selected")) && covered());
                dumpDiagnostics("after-narrow-switch");
                return null;
            });
            await(() -> showingColor(2), 18000);
            onMain(() -> { require(field("texture") != null && field("texture") != wideSurface && field("textureView") != null); return null; });
            dumpAfterUiThread("after-narrow-frame");
            phase = "focus change back to fixture feed";
            Object narrowSurface = onMain(() -> field("texture"));
            onMain(() -> {
                require(field("texture") != null);
                dumpDiagnostics("before-ui-restore");
                require(feedTile("ui").performClick());
                require("ui".equals(field("selected")) && covered());
                dumpDiagnostics("after-ui-restore");
                return null;
            });
            await(this::showingDecodedVideo, 18000);
            onMain(() -> { require(field("texture") != null && field("texture") != narrowSurface && field("textureView") != null); dumpDiagnostics("ui-frame-restored"); return null; });

            phase = "settings and default single view";
            openSettings();
            onMain(() -> { require(dialogLabel("Multiview: Off") != null); return null; });
            assertFullscreen("settings", "Multiview: Off");
            capture("settings", false);
            closeSettings();
            phase = "return from settings";
            await(() -> activity.hasWindowFocus() && showingDecodedVideo(), 18000);
            assertFullscreen("return", null);

            if (simultaneousMode) {
                phase = "simultaneous thumbnail enable";
                openSettings();
                onMain(() -> {
                    require(dialogLabel("Multiview: Off").performClick());
                    return null;
                });
                await(this::simultaneousRgb, 20000);
                capture("four-panes", false);
                openSettings();
                onMain(() -> {
                    require(dialogLabel("Multiview: On") != null);
                    require(getTargetContext().getSharedPreferences("viewer_settings", Context.MODE_PRIVATE)
                            .getBoolean("multiview", false));
                    return null;
                });
                closeSettings();

                phase = "cancel pending promotion without blanking the primary";
                onMain(() -> {
                    Object sessionBefore = field("session");
                    Object surfaceBefore = field("texture");
                    require(feedTile("wide").performClick());
                    require("wide".equals(field("pendingPrimaryFeed")) && "ui".equals(field("selected")));
                    require(field("texture") == surfaceBefore && !covered()
                            && textureColor((TextureView) field("textureView"), 0));
                    require(feedTile("ui").performClick());
                    require(field("pendingPrimaryFeed") == null && "ui".equals(field("selected")));
                    require(field("session") == sessionBefore && field("texture") == surfaceBefore);
                    return null;
                });
                await(this::simultaneousRgb, 20000);

                phase = "primary switch with unaffected thumbnail";
                TextureView narrowBefore = onMain(() -> thumbnailView("narrow"));
                Object previousPrimarySurface = onMain(() -> field("texture"));
                SurfaceTexture narrowThumbnailSurface = onMain(() -> {
                    require(narrowBefore != null && narrowBefore.isAvailable());
                    SurfaceTexture retained = narrowBefore.getSurfaceTexture();
                    require(retained != null);
                    dumpDiagnostics("before-multiview-wide-switch");
                    require(feedTile("wide").performClick());
                    require("wide".equals(field("pendingPrimaryFeed")) && "ui".equals(field("selected")));
                    require(field("texture") == previousPrimarySurface && !covered());
                    dumpDiagnostics("after-multiview-wide-switch");
                    return retained;
                });
                await(() -> "wide".equals(selected()) && simultaneousRgb()
                        && field("pendingPrimaryFeed") == null
                        && field("texture") != previousPrimarySurface
                        && thumbnailView("narrow") == narrowBefore
                        && narrowBefore.getSurfaceTexture() == narrowThumbnailSurface, 20000);
                dumpAfterUiThread("multiview-wide-restored");

                phase = "independent wide pause";
                signal("lan-pause-wide");
                await(() -> "Reconnecting".equals(state()) && covered()
                        && onlyWidePaused(), 10000);
                phase = "independent wide recovery";
                signal("lan-resume-wide");
                await(this::simultaneousRgb, 20000);

                phase = "single view button releases secondary decoders";
                Object primaryBeforeToggle = onMain(() -> field("texture"));
                require(primaryBeforeToggle != null);
                openSettings();
                onMain(() -> {
                    require(dialogLabel("Multiview: On") != null);
                    require(dialogLabel("Multiview: On").performClick());
                    require(thumbnails().isEmpty());
                    return null;
                });
                await(() -> "wide".equals(selected()) && showingColor(1)
                        && field("texture") == primaryBeforeToggle
                        && leasedFeeds().equals(java.util.Collections.singleton("wide")), 15000);

                phase = "multiview button reinitializes both secondary decoders";
                openSettings();
                onMain(() -> {
                    require(dialogLabel("Multiview: Off").performClick());
                    return null;
                });
                await(() -> "wide".equals(selected()) && field("texture") == primaryBeforeToggle
                        && simultaneousRgb(), 20000);

                phase = "focus loss clears every decoder";
                signal("lan-background");
                await(this::allDecodersDetached, 10000);
                phase = "focus regain restores bounded multiview";
                signal("lan-foreground");
                await(() -> hasFocus() && "wide".equals(selected()) && simultaneousRgb(), 25000);
                result.putString("stream", "\nANDROID_PRODUCT_UI_THREE_FEEDS_PASS\n"
                        + "ANDROID_PRODUCT_UI_SIMULTANEOUS_THREE_SURFACES_PASS\n");
            } else {
                result.putString("stream", "\nANDROID_PRODUCT_UI_PASS\nANDROID_PRODUCT_UI_THREE_FEEDS_PASS\n");
            }
            phase = "driver permission denied";
            onMain(() -> { require(feedTile("driver").performClick()); return null; });
            await(() -> "driver".equals(selected()) && covered() && !thumbnails().containsKey("driver")
                    && "Driver view requires sender permission and local consent".equals(state()), 12000);
            capture("permission-denied", false);
            result.putString("stream", result.getString("stream") + "ANDROID_PRODUCT_UI_FULLSCREEN_PASS\n");
            status = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            String summary = "";
            try {
                if (activity != null) dumpAfterUiThread("failure");
                if (activity != null) summary = onMain(() -> " state=" + state()
                        + " cover=" + covered() + " config=" + (field("config") != null)
                        + " session=" + (field("session") != null)
                        + describeTile("wide") + describeTile("narrow"));
            } catch (Exception | AssertionError ignored) { }
            result.putString("stream", "\nProduct UI test failed at " + phase + " ("
                    + failure.getClass().getSimpleName() + ")" + summary + "\n");
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            finish(status, result);
        }
    }

    private JSONObject readFixture() throws Exception {
        Context context = getTargetContext();
        try (InputStream input = context.openFileInput("lan-fixture.json");
             ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > 16384) throw new IllegalArgumentException("Fixture too large");
                bytes.write(buffer, 0, count);
            }
            return new JSONObject(bytes.toString("UTF-8"));
        } finally {
            context.deleteFile("lan-fixture.json");
        }
    }

    private void signal(String name) throws Exception {
        try (java.io.OutputStream signal = getTargetContext().openFileOutput(name, Context.MODE_PRIVATE)) {
            signal.write(1);
        }
    }

    private void signalAndWait(String name) throws Exception {
        signal("lan-" + name);
        java.io.File ack = getTargetContext().getFileStreamPath("lan-" + name + "-ack");
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (!ack.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        require(ack.exists());
    }

    private int primaryBorder() throws Exception {
        Object color = ((View) field("video")).getTag();
        return color instanceof Integer ? (Integer) color : 0;
    }

    // Draw the empty PIN dialog without removing FLAG_SECURE. No populated
    // credential or certificate is ever included in a screenshot.
    private void capture(String name, boolean localView) throws Exception {
        if (!screenshots) return;
        waitForIdleSync();
        SystemClock.sleep(250); // Allow the compositor to present the asserted UI state.
        if (!localView) {
            onMain(() -> {
                if ("main-video".equals(name)) require(showingDecodedVideo());
                else if ("four-panes".equals(name)) require(simultaneousRgb());
                else if ("disconnected".equals(name)) require("Reconnecting".equals(state()) && covered());
                else if ("permission-denied".equals(name)) require(covered()
                        && "Driver view requires sender permission and local consent".equals(state()));
                else if ("settings".equals(name)) require(dialogLabel("Multiview: Off") != null);
                else if ("mirroring-off".equals(name)) require("Mirroring off".equals(state()) && covered()
                        && primaryBorder() == MiciUi.MUTED);
                else throw new AssertionError("Unknown screenshot state");
                return null;
            });
        }
        if (localView) {
            onMain(() -> {
                View root;
                if ("discovery".equals(name)) {
                    require(state().startsWith("Searching"));
                    root = activity.getWindow().getDecorView();
                } else if ("pairing".equals(name)) {
                    require(dialogLabel("Pair and connect") != null);
                    root = dialogRoot("Pair and connect");
                } else throw new AssertionError("Unknown local screenshot state");
                require(root != null && root.getWidth() > 0 && root.getHeight() > 0);
                Bitmap bitmap = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
                try (java.io.OutputStream out = getTargetContext().openFileOutput("screen-" + name + ".png", Context.MODE_PRIVATE)) {
                    root.draw(new Canvas(bitmap));
                    require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
                } finally {
                    bitmap.recycle();
                }
                return null;
            });
        }
        signal("screen-" + name);
        java.io.File ack = getTargetContext().getFileStreamPath("screen-" + name + "-ack");
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (!ack.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        require(ack.exists());
    }

    private Object field(String name) throws Exception {
        Field field = ProductViewerActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(activity);
    }

    private String state() throws Exception {
        return ((TextView) field("status")).getText().toString();
    }

    private boolean covered() throws Exception {
        View cover = (View) field("cover");
        return cover != null && cover.getVisibility() == View.VISIBLE;
    }

    private boolean showingDecodedVideo() throws Exception {
        View cover = (View) field("cover");
        return "Connected".equals(state()) && cover != null
                && cover.getVisibility() == View.INVISIBLE && showingColor(0);
    }

    private boolean showingColor(int channel) throws Exception {
        View cover = (View) field("cover");
        TextureView view = (TextureView) field("textureView");
        if (!"Connected".equals(state()) || cover == null || cover.getVisibility() != View.INVISIBLE
                || view == null || !view.isAvailable()) return false;
        Bitmap bitmap = view.getBitmap(48, 32);
        if (bitmap == null) return false;
        try {
            for (int y : new int[]{8, 16, 24}) {
                for (int x : new int[]{12, 24, 36}) {
                    int pixel = bitmap.getPixel(x, y);
                    int[] rgb = {(pixel >>> 16) & 255, (pixel >>> 8) & 255, pixel & 255};
                    if (rgb[channel] < 120 || rgb[channel] < rgb[(channel + 1) % 3] + 70
                            || rgb[channel] < rgb[(channel + 2) % 3] + 70) return false;
                }
            }
            return true;
        } finally {
            bitmap.recycle();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> thumbnails() throws Exception {
        return (Map<String, Object>) field("thumbnails");
    }

    private TextureView thumbnailView(String feed) throws Exception {
        Object thumbnail = thumbnails().get(feed);
        if (thumbnail == null) return null;
        Field view = thumbnail.getClass().getDeclaredField("view");
        view.setAccessible(true);
        return (TextureView) view.get(thumbnail);
    }

    @SuppressWarnings("unchecked")
    private View feedTile(String feed) throws Exception {
        View tile = ((Map<String, View>) field("feedTiles")).get(feed);
        require(tile != null);
        return tile;
    }

    private boolean textureColor(TextureView view, int channel) {
        if (view == null || !view.isAvailable()) return false;
        Bitmap bitmap = view.getBitmap(48, 32);
        if (bitmap == null) return false;
        try {
            for (int y : new int[]{8, 16, 24}) {
                for (int x : new int[]{12, 24, 36}) {
                    int pixel = bitmap.getPixel(x, y);
                    int[] rgb = {(pixel >>> 16) & 255, (pixel >>> 8) & 255, pixel & 255};
                    if (rgb[channel] < 120 || rgb[channel] < rgb[(channel + 1) % 3] + 70
                            || rgb[channel] < rgb[(channel + 2) % 3] + 70) return false;
                }
            }
            return true;
        } finally {
            bitmap.recycle();
        }
    }

    private boolean simultaneousRgb() throws Exception {
        TextureView primary = (TextureView) field("textureView");
        Map<String, Object> active = thumbnails();
        String selectedFeed = selected();
        int primaryColor = colorChannel(selectedFeed);
        if (!"Connected".equals(state()) || covered() || !textureColor(primary, primaryColor)
                || active.size() != 2 || active.containsKey("driver")) return false;
        for (String feed : new String[]{"ui", "wide", "narrow"}) {
            if (feed.equals(selectedFeed)) continue;
            Object thumbnail = active.get(feed);
            TextureView view = thumbnailView(feed);
            if (thumbnail == null || !textureColor(view, colorChannel(feed)) || tileCovered(feed)) return false;
        }
        java.util.Set<?> leased = leasedFeeds();
        return leased.size() == 3 && leased.contains("ui") && leased.contains("wide")
                && leased.contains("narrow") && !leased.contains("driver");
    }

    private java.util.Set<?> leasedFeeds() throws Exception {
        Field leasesField = ProductViewerActivity.class.getDeclaredField("DECODER_LEASES");
        leasesField.setAccessible(true);
        Object leases = leasesField.get(null);
        Field held = leases.getClass().getDeclaredField("held");
        held.setAccessible(true);
        return (java.util.Set<?>) held.get(leases);
    }

    private int colorChannel(String feed) {
        if ("ui".equals(feed)) return 0;
        if ("wide".equals(feed)) return 1;
        if ("narrow".equals(feed)) return 2;
        return -1;
    }

    private boolean onlyWidePaused() throws Exception {
        return covered()
                && textureColor(thumbnailView("ui"), 0)
                && textureColor(thumbnailView("narrow"), 2)
                && tileCovered("wide") && !tileCovered("ui") && !tileCovered("narrow");
    }

    private String describeTile(String feed) throws Exception {
        Object thumb = thumbnails().get(feed);
        if (thumb == null) return " " + feed + "=absent";
        Field shade = thumb.getClass().getDeclaredField("shade");
        shade.setAccessible(true);
        TextView view = (TextView) shade.get(thumb);
        TextureView tile = thumbnailView(feed);
        return " " + feed + "=" + view.getText() + "/cover=" + tileCovered(feed)
                + "/available=" + (tile != null && tile.isAvailable());
    }

    private boolean tileCovered(String feed) throws Exception {
        Object thumbnail = thumbnails().get(feed);
        if (thumbnail == null) return true;
        Field shade = thumbnail.getClass().getDeclaredField("shade");
        shade.setAccessible(true);
        return ((View) shade.get(thumbnail)).getVisibility() == View.VISIBLE;
    }

    private String selected() throws Exception { return (String) field("selected"); }

    private void dumpDiagnostics(String phase) throws Exception {
        TextureView primary = (TextureView) field("textureView");
        Object texture = field("texture");
        StringBuilder line = new StringBuilder("PRODUCT_UI_DIAG phase=").append(phase)
                .append(" selected=").append(selected())
                .append(" state=").append(state())
                .append(" primaryCover=").append(covered())
                .append(" primaryTextureView=").append(identity(primary))
                .append(" primarySurfaceTexture=").append(identity(texture))
                .append(" primaryRgb=").append(rgb(primary));
        for (String feed : new String[]{"ui", "wide", "narrow", "driver"}) {
            boolean primaryFeed = feed.equals(selected());
            TextureView view = primaryFeed ? primary : thumbnailView(feed);
            line.append(' ').append(feed).append("Role=")
                    .append(primaryFeed ? "primary" : view == null ? "absent" : "secondary")
                    .append("/state=").append(playbackState(feed, primaryFeed))
                    .append("/view=").append(identity(view))
                    .append(':').append(identity(view == null ? null : view.getSurfaceTexture()))
                    .append("/cover=").append(primaryFeed ? covered() : tileCovered(feed))
                    .append("/rgb=").append(rgb(view));
        }
        line.append(" decoderLeases=").append(decoderLeases());
        System.out.println(line.toString());
    }

    private String playbackState(String feed, boolean primary) throws Exception {
        ViewerSession playback;
        if (primary) {
            playback = (ViewerSession) field("session");
        } else {
            Object thumbnail = thumbnails().get(feed);
            if (thumbnail == null) return "absent";
            Field playbackField = thumbnail.getClass().getDeclaredField("playback");
            playbackField.setAccessible(true);
            playback = (ViewerSession) playbackField.get(thumbnail);
        }
        return playback == null ? "not-started" : playback.state();
    }

    private void dumpAfterUiThread(String phase) throws Exception {
        onMain(() -> { dumpDiagnostics(phase); return null; });
    }

    private String decoderLeases() throws Exception {
        Field leasesField = ProductViewerActivity.class.getDeclaredField("DECODER_LEASES");
        leasesField.setAccessible(true);
        Object leases = leasesField.get(null);
        Field held = leases.getClass().getDeclaredField("held");
        held.setAccessible(true);
        return ((java.util.Set<?>) held.get(leases)).toString();
    }

    private static String identity(Object value) {
        return value == null ? "none" : Integer.toHexString(System.identityHashCode(value));
    }

    private static int rgb(TextureView view) {
        if (view == null || !view.isAvailable()) return -1;
        Bitmap bitmap = view.getBitmap(8, 8);
        if (bitmap == null) return -1;
        long sum = 0;
        for (int y = 2; y < 6; y++) for (int x = 2; x < 6; x++) sum += bitmap.getPixel(x, y) & 0xffffff;
        bitmap.recycle();
        return (int) (sum / 16);
    }

    private boolean hasFocus() { return activity != null && activity.hasWindowFocus(); }

    private boolean allDecodersDetached() throws Exception {
        if (field("textureView") != null || field("target") != null || field("session") != null
                || !thumbnails().isEmpty()) return false;
        return leasedFeeds().isEmpty();
    }

    private boolean decodedPixels() throws Exception {
        TextureView view = (TextureView) field("textureView");
        if (view == null || !view.isAvailable()) return false;
        Bitmap bitmap = view.getBitmap(48, 32);
        if (bitmap == null) return false;
        try {
            int[] pixels = new int[48 * 32];
            bitmap.getPixels(pixels, 0, 48, 0, 0, 48, 32);
            int darkest = 255;
            int brightest = 0;
            for (int pixel : pixels) {
                int level = (((pixel >> 16) & 255) + ((pixel >> 8) & 255) + (pixel & 255)) / 3;
                darkest = Math.min(darkest, level);
                brightest = Math.max(brightest, level);
            }
            return brightest >= 128 && brightest - darkest >= 64;
        } finally {
            bitmap.recycle();
        }
    }

    // Measure the child actually installed by setContentView. A fullscreen
    // screenshot or decor alone can still contain an inset content view.
    private void assertFullscreen(String stage, String dialog) throws Exception {
        phase = "fullscreen " + stage;
        await(() -> {
            View decor = dialog == null ? activity.getWindow().getDecorView() : dialogRoot(dialog);
            if (decor == null) return false;
            ViewGroup content = (ViewGroup) decor.findViewById(android.R.id.content);
            if (content == null || content.getChildCount() != 1) return false;
            View root = content.getChildAt(0);
            if (dialog == null) require(root == field("screen"));
            if (!root.isShown() || root.getWidth() == 0 || root.isLayoutRequested()) return false;
            Point display = new Point();
            decor.getDisplay().getRealSize(display);
            int[] origin = new int[2];
            root.getLocationOnScreen(origin);
            Rect visible = new Rect();
            if (!root.getLocalVisibleRect(visible)) return false;
            Bundle report = new Bundle();
            report.putString("stream", "\nFULLSCREEN " + stage + " display=" + display.x + "x" + display.y
                    + " origin=" + origin[0] + "," + origin[1] + " content=" + root.getWidth() + "x" + root.getHeight()
                    + " visible=" + visible.toShortString() + "\n");
            sendStatus(0, report);
            require(origin[0] == 0 && origin[1] == 0 && root.getWidth() == display.x
                    && root.getHeight() == display.y && visible.equals(new Rect(0, 0, display.x, display.y)));
            return true;
        }, 5000);
    }

    private void openSettings() throws Exception {
        onMain(() -> { require(activityControl("Settings").performClick()); return null; });
        await(() -> dialogLabel("Multiview: Off") != null || dialogLabel("Multiview: On") != null, 3000);
    }

    private void closeSettings() throws Exception {
        onMain(() -> { require(dialogLabel("Done").performClick()); return null; });
        await(() -> dialogLabel("Multiview: Off") == null && dialogLabel("Multiview: On") == null, 3000);
    }

    private void enterPin(String pin) throws Exception {
        if (!pin.matches("[0-9]{4}")) throw new AssertionError("Invalid synthetic PIN");
        onMain(() -> {
            for (int i = 0; i < pin.length(); i++) {
                View digit = dialogLabel(pin.substring(i, i + 1));
                require(digit != null && digit.performClick());
            }
            View confirm = dialogLabel("Pair and connect");
            require(confirm != null && confirm.isEnabled() && confirm.performClick());
            return null;
        });
    }

    private boolean dialogContains(String expected) throws Exception {
        View root = dialogRoot("Pair and connect");
        return root != null && containsText(root, expected);
    }

    private static boolean containsText(View root, String expected) {
        if (root instanceof TextView) {
            CharSequence text = ((TextView) root).getText();
            if (text != null && expected.contentEquals(text)) return true;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++)
                if (containsText(group.getChildAt(i), expected)) return true;
        }
        return false;
    }

    private View activityControl(String label) {
        java.util.ArrayList<View> matches = new java.util.ArrayList<>();
        activity.getWindow().getDecorView().findViewsWithText(matches, label,
                View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        for (View view : matches) {
            if (label.contentEquals(view.getContentDescription())) return view;
        }
        throw new AssertionError("Missing control " + label);
    }

    private View dialogLabel(String label) throws Exception {
        View inActivity = find(activity.getWindow().getDecorView(), label);
        if (inActivity != null) return inActivity;
        View root = dialogRoot(label);
        return root == null ? null : find(root, label);
    }

    // API19 window inspection is test-only. It does not alter the secure window.
    private View dialogRoot(String label) throws Exception {
        Class<?> global = Class.forName("android.view.WindowManagerGlobal");
        Object instance = global.getDeclaredMethod("getInstance").invoke(null);
        Field views = global.getDeclaredField("mViews");
        views.setAccessible(true);
        Object roots = views.get(instance);
        View activityRoot = activity.getWindow().getDecorView();
        if (roots instanceof Iterable<?>) {
            for (Object value : (Iterable<?>) roots) {
                View root = (View) value;
                if (root != activityRoot && find(root, label) != null) return root;
            }
        } else if (roots instanceof View[]) {
            for (View root : (View[]) roots) {
                if (root != activityRoot && find(root, label) != null) return root;
            }
        }
        return null;
    }

    private static View find(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView) {
            CharSequence text = ((TextView) root).getText();
            if (text != null && label.contentEquals(text)) return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private <T> T onMain(Callable<T> check) throws Exception {
        FutureTask<T> task = new FutureTask<>(check);
        runOnMainSync(task);
        return task.get();
    }

    private void await(Callable<Boolean> check, long timeout) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < end) {
            if (onMain(check)) return;
            SystemClock.sleep(75);
        }
        throw new AssertionError("Timed out");
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected product UI state");
    }
}
