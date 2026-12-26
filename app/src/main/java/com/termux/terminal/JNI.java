package com.termux.terminal;

/** NET SSH never spawns local processes; these replace Termux's native PTY helpers (keeps the APK free of native code). */
final class JNI {
    public static int createSubprocess(String cmd, String cwd, String[] args, String[] env, int[] pid, int rows, int cols) { throw new UnsupportedOperationException("local shells are not supported"); }
    public static void setPtyWindowSize(int fd, int rows, int cols) {}
    public static int waitFor(int pid) { return 0; }
    public static void close(int fd) {}
}
