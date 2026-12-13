package com.x8bit.bitwarden.ui.platform.feature.settings.systemcredentials

import androidx.navigation3.runtime.EntryProviderScope
import com.bitwarden.ui.platform.navigation.NavigationController
import com.bitwarden.ui.platform.navigation.util.pushEntry
import com.x8bit.bitwarden.ui.platform.feature.settings.SettingsGraph

/**
 * Add the system credentials screen to the settings navigation entries.
 */
fun EntryProviderScope<SettingsGraph>.systemCredentialsDestination(
    onNavigateBack: () -> Unit,
) {
    pushEntry<SettingsGraph.SystemCredentialsRoute> {
        SystemCredentialsScreen(
            onNavigateBack = onNavigateBack,
        )
    }
}

/**
 * Navigate to the system credentials screen.
 */
fun NavigationController<SettingsGraph>.navigateToSystemCredentials() {
    this.navigate(route = SettingsGraph.SystemCredentialsRoute)
}
