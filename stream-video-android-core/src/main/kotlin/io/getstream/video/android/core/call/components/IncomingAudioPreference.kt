/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-video-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.getstream.video.android.core.call.components

/**
 * Thread-safe store for the call's incoming audio preference as configured by
 * `Call.setIncomingAudioEnabled`.
 *
 * Holds both the call-wide default (`sessionIds == null`) and per-session overrides
 * (`sessionIds != null`). A call-wide update clears any prior per-session overrides so the
 * call-wide state applies uniformly to existing and future tracks.
 *
 * [applyFor] and [applyForUnresolvedSession] never hold the internal lock while invoking the
 * caller's `apply` callback (which may proxy onto WebRTC's signaling thread), using a monotonic
 * version counter to re-apply if a concurrent [update] races with track setup.
 */
internal class IncomingAudioPreference {
    private val lock = Any()
    private var defaultEnabled: Boolean = true
    private val sessionOverrides: MutableMap<String, Boolean> = mutableMapOf()
    private var version: Long = 0L

    /**
     * Records the incoming audio preference for all participants ([sessionIds] == `null`) or for
     * specific [sessionIds].
     */
    fun update(enabled: Boolean, sessionIds: List<String>? = null) {
        synchronized(lock) {
            if (sessionIds == null) {
                defaultEnabled = enabled
                sessionOverrides.clear()
            } else {
                sessionIds.forEach { sessionId ->
                    sessionOverrides[sessionId] = enabled
                }
            }
            version++
        }
    }

    /** Returns the current call-wide incoming audio default. */
    fun isDefaultEnabled(): Boolean = synchronized(lock) { defaultEnabled }

    /**
     * Returns whether incoming audio should be enabled for [sessionId], honoring any per-session
     * override first and falling back to the call-wide default.
     */
    fun isEnabledFor(sessionId: String): Boolean = synchronized(lock) {
        sessionOverrides[sessionId] ?: defaultEnabled
    }

    /**
     * Returns whether incoming audio should be enabled for a stream whose owning participant
     * session is not yet resolved (for example, while queued before track lookup prefixes arrive).
     *
     * Returns `false` whenever the call-wide default is disabled or any per-session mute override
     * is active so muted audio cannot leak before the session is identified.
     */
    fun isEnabledForUnresolvedSession(): Boolean = synchronized(lock) {
        defaultEnabled && sessionOverrides.values.all { it }
    }

    /**
     * Applies the current incoming audio preference for [sessionId] via [apply], retrying if
     * [update] runs concurrently while [apply] executes.
     */
    fun applyFor(sessionId: String, apply: (Boolean) -> Unit) {
        while (true) {
            var enabled: Boolean
            var observedVersion: Long
            synchronized(lock) {
                enabled = sessionOverrides[sessionId] ?: defaultEnabled
                observedVersion = version
            }
            apply(enabled)
            val currentVersion = synchronized(lock) { version }
            if (currentVersion == observedVersion) break
        }
    }

    /**
     * Applies the current unresolved-session incoming audio preference via [apply], retrying if
     * [update] runs concurrently while [apply] executes.
     */
    fun applyForUnresolvedSession(apply: (Boolean) -> Unit) {
        while (true) {
            var enabled: Boolean
            var observedVersion: Long
            synchronized(lock) {
                enabled = defaultEnabled && sessionOverrides.values.all { it }
                observedVersion = version
            }
            apply(enabled)
            val currentVersion = synchronized(lock) { version }
            if (currentVersion == observedVersion) break
        }
    }
}
