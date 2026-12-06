package com.copilot.android.core.shizuku

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellCommandPolicyTest {

    @Test
    fun `allows every command shape the tool layer issues`() {
        listOf(
            "getprop ro.product.model",
            "cat /proc/meminfo | head -n 4",
            "pm list packages | wc -l",
            "pm list packages -3",
            "dumpsys battery | head -n 12",
            "ps -A -o PID,RSS,NAME | sort -k2 -nr | head -n 15",
            "am force-stop com.example.app",
            "cmd appops get com.example.app",
            "pm grant com.example.app android.permission.CAMERA",
            "pm revoke com.example.app android.permission.RECORD_AUDIO",
            "settings get system screen_brightness",
            "settings put system screen_brightness \"128\"",
            "am get-standby-bucket com.example.app",
            "am set-standby-bucket com.example.app 30",
            "input keyevent 223",
            "svc power reboot || reboot",
            "svc power shutdown || reboot -p",
            "svc power reboot",
            "reboot",
            "reboot -p",
        ).forEach { assertTrue("should allow: $it", ShellCommandPolicy.isAllowed(it)) }
    }

    @Test
    fun `rejects arbitrary and chained commands`() {
        listOf(
            "rm -rf /",
            "sh -c 'id'",
            "ls -la",
            "echo hi",
            "cat /etc/passwd",
            "getprop",
            "am force-stop",
            "",
            "   ",
        ).forEach { assertFalse("should deny: '$it'", ShellCommandPolicy.isAllowed(it)) }
    }

    @Test
    fun `rejects command injection via separators and substitution`() {
        listOf(
            "getprop ro.product.model; rm -rf /",
            "input keyevent 26; reboot",
            "svc power reboot; ls",
            "cat /proc/meminfo | head -n 4 && id",
            "pm grant com.example.app android.permission.CAMERA extra",
            "settings put system foo bar",
            "settings put system screen_brightness \"1\"; id",
            "svc power reboot && rm -rf /",
            "svc power halt",
            "svc power reboot extra",
            "dumpsys battery | head -n 12 | cat /etc/passwd",
            "pm uninstall com.example.app",
            "settings put global adb_enabled 1",
            "input keyevent 26 && reboot",
            "reboot now",
        ).forEach { assertFalse("should deny: $it", ShellCommandPolicy.isAllowed(it)) }
    }

    @Test
    fun `match is anchored so trailing junk fails`() {
        assertFalse(ShellCommandPolicy.isAllowed("getprop ro.product.model extra"))
        assertFalse(ShellCommandPolicy.isAllowed("reboot; echo done"))
    }
}
