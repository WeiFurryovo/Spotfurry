package com.weifurry.spotfurry.presentation.navigation

/** Return to the existing destination instead of stacking another copy of it. */
internal fun <T> MutableList<T>.openOnce(destination: T) {
    val index = indexOf(destination)
    if (index == -1) {
        add(destination)
    } else {
        while (lastIndex > index) removeAt(lastIndex)
    }
}

internal fun <T> MutableList<T>.backFrom(expected: T) {
    if (size > 1 && last() == expected) removeAt(lastIndex)
}
