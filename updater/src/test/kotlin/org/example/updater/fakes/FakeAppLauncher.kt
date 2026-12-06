package org.example.updater.fakes

import org.example.updater.AppLauncher
import org.example.updater.InstallLayout

/** Counts launches; [onLaunch] lets a test observe the moment of the launch (e.g. event order). */
class FakeAppLauncher(private val onLaunch: (InstallLayout) -> Unit = {}) : AppLauncher {
    var launchCount = 0
        private set

    override fun launch(layout: InstallLayout) {
        launchCount++
        onLaunch(layout)
    }
}
