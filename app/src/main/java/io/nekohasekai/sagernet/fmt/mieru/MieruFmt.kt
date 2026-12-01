/* *****************************************************************************
 * Copyright (C) 2022 by nekohasekai <contact-git@sekai.icu>                  *
 *                                                                            *
 * This program is free software: you can redistribute it and/or modify       *
 * it under the terms of the GNU General Public License as published by       *
 * the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                       *
 *                                                                            *
 * This program is distributed in the hope that it will be useful,            *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 * GNU General Public License for more details.                               *
 *                                                                            *
 * You should have received a copy of the GNU General Public License          *
 * along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                            *
 ******************************************************************************/

package io.nekohasekai.sagernet.fmt.mieru

import io.nekohasekai.sagernet.ktx.toStringPretty
import moe.matsuri.nb4a.SingBoxOptions
import org.json.JSONArray
import org.json.JSONObject

fun MieruBean.buildMieruConfig(port: Int): String {
    val serverInfo = JSONArray().apply {
        put(
            JSONObject().apply {
                put("ipAddress", finalAddress)
                put(
                    "portBindings",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("port", finalPort)
                                put("protocol", protocol)
                            },
                        )
                    },
                )
            },
        )
    }
    return JSONObject().apply {
        put("activeProfile", "default")
        put("socks5Port", port)
        // TODO: follow NekoBox logging level.
        put("loggingLevel", "INFO")
        put(
            "profiles",
            JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("profileName", "default")
                        put(
                            "user",
                            JSONObject().apply {
                                put("name", username)
                                put("password", password)
                            },
                        )
                        put("servers", serverInfo)
                        put("mtu", mtu)
                    },
                )
            },
        )
    }.toStringPretty()
}

/**
 * 原生 Mieru v3 outbound（sing-box fork 內建 protocol/mieru）。
 * fork 的 option 用 server_ports（list），不是上游 port_range 字串。
 */
fun buildSingBoxOutboundMieruBean(bean: MieruBean): SingBoxOptions.Outbound_MieruOptions {
    return SingBoxOptions.Outbound_MieruOptions().apply {
        type = "mieru"
        server = bean.finalAddress
        val ports = bean.portRange?.trim()?.takeIf { it.isNotBlank() }
        if (ports != null) {
            // 支援 "1000,1001" 或 "1000-1005"；fork server_ports 是 list
            server_ports = ports.split(',', ':').flatMap { part ->
                val range = part.trim().split('-')
                if (range.size == 2) {
                    val a = range[0].toIntOrNull(); val b = range[1].toIntOrNull()
                    if (a != null && b != null && b >= a) (a..b).map { it.toString() } else listOf(part.trim())
                } else listOf(part.trim())
            }
        } else {
            server_ports = listOf(bean.finalPort.toString())
        }
        transport = if (bean.protocol.equals("UDP", ignoreCase = true)) "UDP" else "TCP"
        username = bean.username
        password = bean.password
        bean.multiplexing?.takeIf { it.isNotBlank() }?.let { multiplexing = it }
        bean.handshakeMode?.takeIf { it.isNotBlank() }?.let { handshake_mode = it }
        bean.trafficPattern?.takeIf { it.isNotBlank() }?.let { traffic_pattern = it }
        if (bean.protocol.equals("UDP", ignoreCase = true) && bean.mtu != null && bean.mtu!! in 1280..1500) {
            mtu = bean.mtu
        }
    }
}
