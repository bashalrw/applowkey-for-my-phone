package com.wifimapper.app.domain.slam

import com.wifimapper.app.data.model.TrackingFrame
import com.wifimapper.app.data.model.TrackingMode
import kotlinx.coroutines.flow.StateFlow

interface SpatialTracker {
    val mode: TrackingMode
    val trackingFlow: StateFlow<TrackingFrame>

    fun start()
    fun stop()
    fun resetOrigin()
}
