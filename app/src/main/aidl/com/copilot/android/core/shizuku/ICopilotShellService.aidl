package com.copilot.android.core.shizuku;

interface ICopilotShellService {
    /** Runs [command] via `sh -c` as the Shizuku user (shell/root). */
    String exec(String command);
}
