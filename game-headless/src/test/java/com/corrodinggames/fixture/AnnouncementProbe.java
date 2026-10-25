package com.corrodinggames.fixture;

import java.util.ArrayList;
import java.util.List;

/** Test-only stand-in for the official NetworkEngine announcement call shape. */
public final class AnnouncementProbe {
    public final List<String> sent = new ArrayList<>();

    public void j(String text) {
        sent.add(text);
    }

    public void d(float seconds) {
        j("Game ended by host. Returning to battleroom in " + (int) seconds + " seconds...");
    }
}
