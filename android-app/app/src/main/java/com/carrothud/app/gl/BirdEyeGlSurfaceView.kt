package com.carrothud.app.gl

import android.content.Context
import android.opengl.GLSurfaceView
import com.carrothud.app.data.interp.TelemetryInterpolator

/**
 * Continuous 60fps OpenGL ES 3.0 SurfaceView hosting BirdEyeGlRenderer.
 */
class BirdEyeGlSurfaceView(
    context: Context,
    interpolator: TelemetryInterpolator,
    onLabelsProjected: (List<ProjectedObjectLabel>) -> Unit,
) : GLSurfaceView(context) {

    val birdEyeRenderer: BirdEyeGlRenderer

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        preserveEGLContextOnPause = true
        birdEyeRenderer = BirdEyeGlRenderer(interpolator, onLabelsProjected)
        setRenderer(birdEyeRenderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }
}
