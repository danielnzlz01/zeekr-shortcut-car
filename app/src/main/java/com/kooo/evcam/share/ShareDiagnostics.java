/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.share;

import android.content.Context;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;

/**
 * 「发送到手机」这条链路的实测情况，写进诊断报告。
 *
 * <h3>为什么要单独一节</h3>
 *
 * <p>扫码打不开时，问题可能在三个地方：<b>网卡上根本没有可用地址</b>、
 * <b>地址挑错了</b>、或者<b>端口起不来</b>。这三件事在车上都看不出来，
 * 从截图更看不出来 —— 只能让报告把它们分开写清楚。</p>
 *
 * <p>报告是随时导出的，不要求分享服务正在运行，所以这里不去碰
 * {@link FileShareServer} 的实例，只做两件不干扰任何东西的事：
 * 列地址、试着占一个端口再立刻放掉。</p>
 */
public final class ShareDiagnostics {

    private ShareDiagnostics() {
    }

    public static void appendTo(StringBuilder sb, Context context) {
        sb.append("## Send to Phone (LAN)").append('\n');

        List<LocalNetwork.Endpoint> endpoints = LocalNetwork.enumerate();
        if (endpoints.isEmpty()) {
            sb.append("Available IPv4 addresses: none").append('\n');
            sb.append("Note: QR download requires both devices on the same LAN/hotspot.")
                    .append('\n');
        } else {
            sb.append("Available IPv4 addresses (priority order, first is default):").append('\n');
            for (int i = 0; i < endpoints.size(); i++) {
                LocalNetwork.Endpoint endpoint = endpoints.get(i);
                sb.append(i == 0 ? "  * " : "    ")
                        .append(endpoint.address)
                        .append("  iface=").append(endpoint.interfaceName)
                        .append("  kind=").append(endpoint.kind)
                        .append('\n');
            }
            sb.append("Note: HOTSPOT is used when the head unit hosts a hotspot; ")
                    .append("WIFI is used when connected to a phone hotspot.").append('\n');
        }

        sb.append("Port availability: ").append(probePort()).append('\n');
        sb.append('\n');
    }

    private static String probePort() {
        ServerSocket socket = null;
        try {
            socket = new ServerSocket(0);
            return "available (bound test port " + socket.getLocalPort() + ", released)";
        } catch (IOException e) {
            return "unavailable: " + e.getMessage();
        } catch (SecurityException e) {
            return "denied by security policy: " + e.getMessage();
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
