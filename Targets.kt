package com.example.trafficrouter

import android.content.pm.PackageManager

/** The apps whose traffic is routed through the VPN. */
object Targets {
    val OPERA_MINI = listOf("com.opera.mini.native", "com.opera.mini.native.beta")
    const val MT5 = "net.metaquotes.metatrader5"

    val ALL: List<String> = OPERA_MINI + MT5

    fun isInstalled(pm: PackageManager, pkg: String): Boolean = try {
        pm.getPackageInfo(pkg, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun installed(pm: PackageManager): List<String> = ALL.filter { isInstalled(pm, it) }

    fun groupFor(pkg: String?): TrafficMonitor.Group = when {
        pkg == null -> TrafficMonitor.Group.OTHER
        pkg in OPERA_MINI -> TrafficMonitor.Group.OPERA
        pkg == MT5 -> TrafficMonitor.Group.MT5
        else -> TrafficMonitor.Group.OTHER
    }
}
