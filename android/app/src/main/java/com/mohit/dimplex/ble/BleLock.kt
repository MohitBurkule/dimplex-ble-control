package com.mohit.dimplex.ble

import kotlinx.coroutines.sync.Mutex

/**
 * Process-wide BLE mutual exclusion. Heaters accept one connection at a time, so every path that
 * touches a heater — the UI, Tasker, TrackerService's polling loop and the hub HTTP server — must
 * serialise. They all go through [HeaterController], which takes this mutex for the whole
 * connect/work/disconnect sequence, so one shared lock is enough and polling and hub commands can
 * never overlap.
 *
 * Not re-entrant: never call a [HeaterController] operation while already holding it.
 */
object BleLock {
    val mutex = Mutex()
}
