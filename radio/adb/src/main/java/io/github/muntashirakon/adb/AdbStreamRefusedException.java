// SPDX-License-Identifier: GPL-3.0-or-later OR Apache-2.0

package io.github.muntashirakon.adb;

import java.net.ConnectException;

/**
 * Radio: the ADB daemon answered and turned the request down, so the service never started. The connection still works.
 */
public class AdbStreamRefusedException extends ConnectException {
    AdbStreamRefusedException() {
        super("ADB refused to start this.");
    }
}
