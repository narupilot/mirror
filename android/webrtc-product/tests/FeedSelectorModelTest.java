package com.nemesis.viewer.diagnostic;

import java.util.Arrays;
import java.util.List;

public final class FeedSelectorModelTest {
    public static void main(String[] args) {
        String[] order = {"ui", "wide", "narrow", "driver"};
        if (FeedSelectorModel.FEEDS.size() != order.length) throw new AssertionError("four canonical feeds");
        for (int primary = 0; primary < order.length; primary++) {
            for (int index = 0; index < order.length; index++) {
                String feed = order[index];
                if (!feed.equals(FeedSelectorModel.FEEDS.get(index))) throw new AssertionError("feed order");
                String state = FeedSelectorModel.previewStatus(feed, order[primary]);
                if (primary == index && !"Displayed in main view".equals(state)) {
                    throw new AssertionError("selected feed status");
                }
                String inactive = "driver".equals(feed) ? "Sender consent required · tap to view"
                        : "No live preview · tap to view";
                if (primary != index && !inactive.equals(state)) {
                    throw new AssertionError("thumbnail must not claim to be live");
                }
            }
            List<String> cards = FeedSelectorModel.secondaryCards(order[primary]);
            List<String> expected = primary == 0 ? Arrays.asList("wide", "narrow", "driver")
                    : primary == 1 ? Arrays.asList("ui", "narrow", "driver")
                    : primary == 2 ? Arrays.asList("ui", "wide", "driver")
                    : Arrays.asList("ui", "wide", "narrow");
            if (!expected.equals(cards)) throw new AssertionError("canonical secondary card order for " + order[primary]);
        }
        System.out.println("FeedSelectorModelTest: PASS");
    }
}
