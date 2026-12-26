package app.supervpn.android.data

import app.supervpn.android.BuildConfig

internal fun Settings.forUnderlay(hasPublicIpv6: Boolean): Settings =
    if (ipv6Enabled && !hasPublicIpv6) copy(ipv6Enabled = false) else this

internal fun Settings.appScope(): String = when (perAppMode) {
    "only" -> "仅 ${perAppPackages.size} 个应用"
    "bypass" -> "绕过 ${perAppPackages.size} 个应用"
    else -> "全部应用"
}

/** An empty Android allow-list would silently include every app. */
internal fun Collection<String>.routablePackages(): List<String> =
    filter { it.isNotBlank() && it != BuildConfig.APPLICATION_ID }.distinct()

internal fun Settings.needsAppSelection(isAvailable: (String) -> Boolean): Boolean =
    perAppMode == "only" && perAppPackages.routablePackages().none(isAvailable)

/** The VPN builder is authoritative, even after a successful PackageManager preflight. */
internal fun Settings.applyAllowList(allow: (String) -> Boolean): Boolean {
    check(perAppMode == "only")
    return perAppPackages.routablePackages().count(allow) > 0
}
