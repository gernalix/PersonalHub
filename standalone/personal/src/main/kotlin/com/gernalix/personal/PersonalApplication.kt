package com.gernalix.personal

import com.gernalix.common.settings.LocalIntegration
import com.gernalix.common.settings.SettingsApplication
import com.gernalix.common.settings.ServiceOption

/** Only this distribution can offer a product-specific, independently operable Data Bridge. */
open class PersonalApplication : SettingsApplication() {
    final override val distribution: String get() = getString(R.string.personal_build)
    protected open val dataBridge: LocalIntegration? = null

    final override fun services(): List<ServiceOption> = super.services() +
        listOfNotNull(dataBridge?.let { ServiceOption("personal_bridge", getString(R.string.personal_bridge_title), it) })
}
