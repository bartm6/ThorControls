package com.thor.controls;

/** A chosen app, or one game detected inside it. Settings are read live from ProfileStore. */
final class Profile {
    final String id;
    final String packageName;
    final String name;
    final boolean game;

    Profile(String id, String packageName, String name, boolean game) {
        this.id = id;
        this.packageName = packageName;
        this.name = name;
        this.game = game;
    }
}
