package com.carrothud.app.gl

import android.opengl.GLES30

/**
 * Lightweight OpenGL ES 3.0 vertex-colored shader with smooth horizon distance fog
 * matching the deep matte dark asphalt aesthetic (#0D1016).
 */
class ShaderProgram {
    val programId: Int
    val uMvpLoc: Int
    val uFogStartLoc: Int
    val uFogEndLoc: Int
    val uFogColorLoc: Int

    init {
        val vs = compile(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        programId = GLES30.glCreateProgram()
        GLES30.glAttachShader(programId, vs)
        GLES30.glAttachShader(programId, fs)
        GLES30.glLinkProgram(programId)
        val status = IntArray(1)
        GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(programId)
            GLES30.glDeleteProgram(programId)
            throw RuntimeException("GLES30 program link failed: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        uMvpLoc = GLES30.glGetUniformLocation(programId, "uMvp")
        uFogStartLoc = GLES30.glGetUniformLocation(programId, "uFogStart")
        uFogEndLoc = GLES30.glGetUniformLocation(programId, "uFogEnd")
        uFogColorLoc = GLES30.glGetUniformLocation(programId, "uFogColor")
    }

    fun use(mvp: FloatArray, fogStart: Float = 55f, fogEnd: Float = 105f) {
        GLES30.glUseProgram(programId)
        GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvp, 0)
        GLES30.glUniform1f(uFogStartLoc, fogStart)
        GLES30.glUniform1f(uFogEndLoc, fogEnd)
        GLES30.glUniform3f(uFogColorLoc, 0.051f, 0.063f, 0.086f) // #0D1016
    }

    fun release() {
        GLES30.glDeleteProgram(programId)
    }

    private fun compile(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(id)
            GLES30.glDeleteShader(id)
            throw RuntimeException("GLES30 shader compile failed: $log")
        }
        return id
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec4 aColor;
            uniform mat4 uMvp;
            out vec4 vColor;
            out float vForwardDist;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vColor = aColor;
                vForwardDist = max(0.0, -aPos.z);
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            in vec4 vColor;
            in float vForwardDist;
            uniform float uFogStart;
            uniform float uFogEnd;
            uniform vec3 uFogColor;
            out vec4 fragColor;
            void main() {
                float fog = clamp((vForwardDist - uFogStart) / max(1.0, (uFogEnd - uFogStart)), 0.0, 1.0);
                vec3 rgb = mix(vColor.rgb, uFogColor, fog * 0.92);
                float alpha = vColor.a * (1.0 - fog * 0.85);
                fragColor = vec4(rgb, alpha);
            }
        """
    }
}
