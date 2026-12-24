// SPDX-License-Identifier: GPL-3.0-or-later OR Apache-2.0

package io.github.muntashirakon.adb;

import java.io.IOException;

/**
 * Radio: there was no ADB connection when a stream was asked for, so nothing was sent.
 */
public class AdbNotConnectedException extends IOException {
    AdbNotConnectedException() {
        super("Not connected to ADB.");
    }
}
