package com.nemesis.viewer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class ViewerSessionTest {
    private static final class Task {
        final long delay;
        final long due;
        final Runnable run;
        boolean canceled;
        Task(long delay, long now, Runnable run) { this.delay = delay; this.due = now + delay; this.run = run; }
    }

    private static final class FakePeer implements ViewerSession.Peer {
        ViewerSession.Callback callback;
        int closes;
        @Override public void start(ViewerSession.Callback callback) { this.callback = callback; }
        @Override public void close() {
            closes++;
            callback.onClosed(new IOException("synchronous close"));
        }
        void frame() { callback.onFrame(new byte[]{1}); }
        void lose() { callback.onClosed(new IOException("transport lost")); }
    }

    private static final class Fixture implements ViewerSession.Listener {
        final List<Task> tasks = new ArrayList<>();
        final List<FakePeer> peers = new ArrayList<>();
        long now;
        final ViewerSession session = new ViewerSession(this::schedule, () -> now, feed -> {
            FakePeer peer = new FakePeer();
            peers.add(peer);
            return peer;
        }, this);
        byte[] frame;

        ViewerSession.Cancel schedule(long delay, Runnable run) {
            Task task = new Task(delay, now, run);
            tasks.add(task);
            return () -> task.canceled = true;
        }
        Task last() { return tasks.get(tasks.size() - 1); }
        FakePeer peer() { return peers.get(peers.size() - 1); }
        void fire(long delay) {
            Task task = last();
            check(task.delay == delay && !task.canceled, "active timer " + delay);
            now = Math.max(now, task.due);
            task.run.run();
        }
        void state(String expected, boolean visible) {
            check(expected.equals(session.state()), "expected " + expected + " got " + session.state());
            check((frame != null) == visible, "frame visibility for " + expected);
        }
        @Override public void onFrame(String feed, byte[] frame) { this.frame = frame; }
        @Override public void onState(String state, String feed) { }
    }

    public static void main(String[] args) {
        Fixture steady = new Fixture();
        steady.session.switchFeed("ui");
        steady.peer().frame();
        int steadyTimers = steady.tasks.size();
        for (int i = 0; i < 100; i++) steady.peer().frame();
        check(steady.tasks.size() == steadyTimers,
                "steady playback must not schedule a new watchdog per frame");
        steady.now = 1000;
        steady.peer().frame();
        steady.fire(1500);
        steady.state("receiving", true);
        check(steady.last().delay == 1000, "watchdog uses time since the latest frame");
        steady.fire(1000);
        steady.state("stale", false);
        steady.session.close();
        Fixture fixture = new Fixture();
        fixture.session.switchFeed("ui");
        fixture.state("connecting", false);
        FakePeer first = fixture.peer();
        Task connectTimeout = fixture.last();
        first.frame();
        fixture.state("receiving", true);
        Task watchdog = fixture.last();
        first.frame();
        connectTimeout.run.run();
        check(fixture.last() == watchdog, "fresh frame keeps existing watchdog");
        fixture.state("receiving", true);
        fixture.fire(1500);
        fixture.state("stale", false);
        check(first.closes == 1, "stale peer closes exactly once");
        fixture.fire(250);
        fixture.state("connecting", false);
        first.frame();
        first.lose();
        fixture.state("connecting", false);
        fixture.fire(8000);
        fixture.state("reconnecting", false);
        fixture.fire(500);
        fixture.peer().frame();
        fixture.peer().lose();
        fixture.state("reconnecting", false);
        fixture.fire(250);
        FakePeer current = fixture.peer();
        current.frame();
        int scheduled = fixture.tasks.size();
        current.callback.onClosed(new LanOfferClient.OfferRejectedException(403));
        current.frame();
        fixture.state("permission_denied", false);
        check(fixture.tasks.size() == scheduled, "permission denial must be terminal and must not retry");
        fixture.session.switchFeed("ui");
        current = fixture.peer();
        current.frame();
        scheduled = fixture.tasks.size();
        current.callback.onClosed(new LanOfferClient.OfferRejectedException(423));
        current.frame();
        current.lose();
        fixture.state("sharing_off", false);
        check(fixture.tasks.size() == scheduled, "owner-disabled sharing must not retry");
        fixture.session.switchFeed("ui");
        current = fixture.peer();
        current.frame();
        scheduled = fixture.tasks.size();
        current.callback.onClosed(new LanOfferClient.OfferRejectedException(401));
        current.frame();
        current.lose();
        fixture.state("authentication_failed", false);
        check(fixture.tasks.size() == scheduled, "authentication must not retry");
        fixture.session.switchFeed("ui");
        FakePeer untrusted = fixture.peer();
        scheduled = fixture.tasks.size();
        untrusted.callback.onClosed(new javax.net.ssl.SSLHandshakeException("untrusted"));
        untrusted.frame();
        fixture.state("trust_failed", false);
        check(fixture.tasks.size() == scheduled, "TLS trust failure must not retry");
        fixture.session.switchFeed("wide");
        FakePeer unavailable = fixture.peer();
        unavailable.frame();
        scheduled = fixture.tasks.size();
        unavailable.callback.onClosed(new LanOfferClient.OfferRejectedException(503));
        unavailable.frame();
        fixture.state("feed_unavailable", false);
        check(fixture.tasks.size() == scheduled + 1 && fixture.last().delay == 250,
                "unavailable source starts with a bounded per-session backoff");
        fixture.fire(250);
        fixture.peer().frame();
        fixture.state("receiving", true);
        fixture.session.switchFeed("driver");
        fixture.state("connecting", false);
        FakePeer driver = fixture.peer();
        driver.frame();
        fixture.state("receiving", true);
        driver.callback.onClosed(new LanOfferClient.OfferRejectedException(403));
        driver.frame();
        fixture.state("permission_denied", false);
        fixture.session.switchFeed("wide");
        FakePeer wide = fixture.peer();
        wide.frame();
        fixture.session.switchFeed("narrow");
        wide.frame();
        fixture.state("connecting", false);
        FakePeer narrow = fixture.peer();
        narrow.frame();
        fixture.session.revoke();
        fixture.session.close();
        narrow.frame();
        fixture.state("revoked", false);
        check(narrow.closes == 1, "revocation closes once");
        Fixture closing = new Fixture();
        closing.session.switchFeed("ui");
        closing.peer().frame();
        closing.session.close();
        closing.state("closed", false);
        Fixture primary = new Fixture();
        Fixture road = new Fixture();
        primary.session.switchFeed("ui");
        road.session.switchFeed("wide");
        primary.peer().frame();
        scheduled = road.tasks.size();
        road.peer().callback.onClosed(new LanOfferClient.OfferRejectedException(403));
        primary.state("receiving", true);
        road.state("permission_denied", false);
        check(road.tasks.size() == scheduled, "secondary scope denial does not retry");
        road.session.switchFeed("wide");
        scheduled = road.tasks.size();
        road.peer().callback.onClosed(new LanOfferClient.OfferRejectedException(503));
        primary.state("receiving", true);
        road.state("feed_unavailable", false);
        check(road.tasks.size() == scheduled + 1 && road.last().delay == 250,
                "secondary source/capacity denial schedules only its own bounded retry");
        road.fire(250);
        scheduled = road.tasks.size();
        road.peer().callback.onClosed(new LanOfferClient.OfferRejectedException(503));
        primary.state("receiving", true);
        road.state("feed_unavailable", false);
        check(road.tasks.size() == scheduled + 1 && road.last().delay == 500,
                "repeated unavailable feed uses exponential backoff");
        road.session.close();
        road.state("closed", false);
        primary.state("receiving", true);
        Fixture backoff = new Fixture();
        backoff.session.switchFeed("narrow");
        long[] retryDelays = {250, 500, 1000, 2000, 4000, 8000, 16000, 32000, 32000};
        for (int index = 0; index < retryDelays.length; index++) {
            backoff.peer().callback.onClosed(new LanOfferClient.OfferRejectedException(503));
            backoff.state("feed_unavailable", false);
            check(backoff.last().delay == retryDelays[index],
                    "503 backoff at attempt " + index + " expected " + retryDelays[index]);
            if (index + 1 < retryDelays.length) backoff.fire(retryDelays[index]);
        }
        backoff.session.close();
        System.out.println("ViewerSessionTest: PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
