package com.mycloner.app.core

import android.content.pm.ApplicationInfo

/** One app cloned into one space. The same package can be cloned into any number of spaces. */
data class Clone(
    val userId: Int,
    val packageName: String,
    /** The app's own name. */
    val label: String,
    /** The name the user gave this clone, if any. */
    val customLabel: String?,
    /** False when device spoofing is switched off for this one clone. */
    val spoofEnabled: Boolean,
    val info: ApplicationInfo,
) {
    val displayLabel: String get() = customLabel ?: label
}

/** A numbered space. Space N is the engine's virtual user N - 1. */
data class Space(
    val userId: Int,
    val clones: List<Clone>,
    val spoofEnabled: Boolean,
    /** The device model the space presents while spoofing is on. */
    val deviceModel: String,
) {
    val number: Int get() = numberOf(userId)

    companion object {
        fun numberOf(userId: Int): Int = userId + 1
    }
}

/** An app installed on the phone that can be picked for cloning. */
data class HostApp(
    val packageName: String,
    val label: String,
    val info: ApplicationInfo,
    val isSystem: Boolean,
    /** The numbers of the spaces that already hold a clone of this app. */
    val clonedInSpaces: List<Int>,
)
