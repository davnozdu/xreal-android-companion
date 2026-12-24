package org.xrealstream;

/** Names that the glasses' portal and their exFAT/ext4 storage accept. */
final class FileNames {
    private FileNames() {}

    static String clean(String name) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        while (s.contains("..")) s = s.replace("..", ".");     // the portal refuses any path with ".."
        s = s.trim();
        return s.isEmpty() || s.equals(".") ? "file" : s;
    }
}
