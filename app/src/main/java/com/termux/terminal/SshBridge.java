package com.termux.terminal;

/** Lets a TerminalSession be driven by an SSH channel instead of a local subprocess. */
public final class SshBridge {
    private SshBridge() {}
    public static TerminalSession create(TerminalSessionClient client, int cols, int rows) {
        TerminalSession s = new TerminalSession("/system/bin/sh", "/", new String[0], new String[0], 3000, client);
        s.mEmulator = new TerminalEmulator(s, cols, rows, 3000, client);
        s.mShellPid = Integer.MAX_VALUE; // marks the session "running" so typed input is queued for the SSH channel
        return s;
    }
    /** Blocks until the user typed something; returns -1 when closed. */
    public static int readInput(TerminalSession s, byte[] buf) { return s.mTerminalToProcessIOQueue.read(buf, true); }
    public static void close(TerminalSession s) { s.mTerminalToProcessIOQueue.close(); }
}
