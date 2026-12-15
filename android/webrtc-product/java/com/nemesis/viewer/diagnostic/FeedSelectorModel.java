package com.nemesis.viewer.diagnostic;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Canonical product feed order and labels. */
final class FeedSelectorModel {
    static final List<String> FEEDS = Collections.unmodifiableList(
            Arrays.asList("ui", "wide", "narrow", "driver"));

    static boolean supports(String feed) {
        return FEEDS.contains(feed);
    }

    /** Secondary selectors retain canonical order. */
    static List<String> secondaryCards(String primary) {
        if (!supports(primary)) throw new IllegalArgumentException("Feed unavailable");
        List<String> result = new ArrayList<>();
        for (String feed : FEEDS) if (!feed.equals(primary)) result.add(feed);
        return Collections.unmodifiableList(result);
    }

    static String shortTitle(String feed) {
        String title = title(feed);
        return "ui".equals(feed) ? title : title.substring(0, title.indexOf(' '));
    }

    static String title(String feed) {
        switch (feed) {
            case "ui": return "Comma UI";
            case "wide": return "Wide Road";
            case "narrow": return "Narrow Road";
            case "driver": return "Driver Monitoring";
            default: throw new IllegalArgumentException("Feed unavailable");
        }
    }

    static String previewStatus(String feed, String primary) {
        if (!supports(feed) || !supports(primary)) throw new IllegalArgumentException("Feed unavailable");
        if (feed.equals(primary)) return "Displayed in main view";
        return "driver".equals(feed) ? "Sender consent required · tap to view"
                : "No live preview · tap to view";
    }

    private FeedSelectorModel() { }
}
