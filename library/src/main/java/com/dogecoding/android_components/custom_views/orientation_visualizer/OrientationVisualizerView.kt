package com.dogecoding.android_components.custom_views.orientation_visualizer

import android.content.Context
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.AttributeSet
import android.util.Log
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.sqrt

/**
 * A GLSurfaceView that visualizes 3D orientation using an OBJ model.
 * Supports automatic centering, scaling, runtime model loading, and MTL material colors.
 */
open class OrientationVisualizerView(context: Context, attrs: AttributeSet? = null) :
    GLSurfaceView(context, attrs) {

    protected val renderer = ModelRenderer()

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(true)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    /**
     * Updates the orientation of the displayed model.
     * @param pitch In degrees.
     * @param roll In degrees.
     * @param yaw In degrees.
     */
    open fun updateOrientation(pitch: Float, roll: Float, yaw: Float) {
        renderer.setRotation(pitch, roll, yaw)
    }

    /**
     * Updates the translation of the model.
     */
    open fun updateTranslation(x: Float, y: Float, z: Float) {
        renderer.setTranslation(x, y, z)
    }

    /**
     * Updates the scale multiplier for the model.
     */
    fun updateScale(scale: Float) {
        renderer.setScale(scale)
    }

    /**
     * Updates the global alpha (transparency) of the model.
     */
    fun updateAlpha(alpha: Float) {
        renderer.setAlpha(alpha)
    }

    /**
     * Updates the camera position.
     */
    fun updateCamera(
        eyeX: Float,
        eyeY: Float,
        eyeZ: Float,
        centerX: Float = 0f,
        centerY: Float = 0f,
        centerZ: Float = 0f
    ) {
        renderer.setCamera(eyeX, eyeY, eyeZ, centerX, centerY, centerZ)
    }

    /**
     * Updates the lighting parameters.
     * @param lightDir The direction of the light source [x, y, z].
     * @param lightColor The color of the light [r, g, b].
     * @param ambient The ambient light strength (0.0 to 1.0).
     */
    fun updateLighting(
        lightDir: FloatArray? = null,
        lightColor: FloatArray? = null,
        ambient: Float? = null
    ) {
        renderer.setLighting(lightDir, lightColor, ambient)
    }

    /**
     * Loads an OBJ model from a raw resource.
     * Automatically looks for a matching _mtl raw resource if present (e.g. orientation_shape_mtl).
     */
    fun setModelResource(resId: Int) {
        val entryName = try { context.resources.getResourceEntryName(resId) } catch (_: Exception) { null }
        val mtlResId = if (entryName != null) {
            context.resources.getIdentifier("${entryName}_mtl", "raw", context.packageName)
        } else 0

        renderer.setPendingModel(resId, if (mtlResId != 0) mtlResId else null)
    }

    /**
     * Loads a propeller OBJ model from a raw resource.
     * Automatically looks for a matching _mtl raw resource if present.
     */
    fun setPropellerResource(resId: Int) {
        val entryName = try { context.resources.getResourceEntryName(resId) } catch (_: Exception) { null }
        val mtlResId = if (entryName != null) {
            context.resources.getIdentifier("${entryName}_mtl", "raw", context.packageName)
        } else 0

        renderer.setPendingPropeller(resId, if (mtlResId != 0) mtlResId else null)
    }

    /**
     * Loads a dedicated pusher/thruster propeller OBJ model from a raw resource.
     * If not set, falls back to the main propeller model rendered in carbon black.
     */
    fun setPusherPropellerResource(resId: Int) {
        val entryName = try { context.resources.getResourceEntryName(resId) } catch (_: Exception) { null }
        val mtlResId = if (entryName != null) {
            context.resources.getIdentifier("${entryName}_mtl", "raw", context.packageName)
        } else 0

        renderer.setPendingPusherPropeller(resId, if (mtlResId != 0) mtlResId else null)
    }

    /**
     * Selects which lift-propeller meshes are mirrored, in FL, FR, RL, RR bit order.
     */
    fun setPropellerMirrorMask(mask: Int) {
        require(mask in 0..0x0f) { "Propeller mirror mask must contain only four lift motors" }
        renderer.setPropellerMirrorMask(mask)
    }

    /**
     * Updates the individual motor propeller rotation angles in degrees.
     */
    open fun updateMotorAngles(fl: Float, fr: Float, rl: Float, rr: Float, fwd: Float) {
        renderer.setMotorAngles(fl, fr, rl, rr, fwd)
    }

    /**
     * Updates the ground floor grid and contact shadow parameters.
     * @param gridOffsetX Scrolling offset X (integrated world position)
     * @param gridOffsetZ Scrolling offset Z (integrated world position)
     * @param droneX Horizontal world position of the drone
     * @param droneZ Longitudinal world position of the drone
     * @param hoverAltitude Hover altitude in 3D units above the floor
     */
    open fun updateGroundGrid(
        gridOffsetX: Float,
        gridOffsetZ: Float,
        droneX: Float = 0f,
        droneZ: Float = 0f,
        hoverAltitude: Float = 0f
    ) {
        renderer.setGroundGrid(gridOffsetX, gridOffsetZ, droneX, droneZ, hoverAltitude)
    }

    /**
     * Enables or disables the ground grid plane.
     */
    fun setGroundGridEnabled(enabled: Boolean) {
        renderer.setGroundGridEnabled(enabled)
    }

    companion object {
        val MOTOR_POSITIONS = floatArrayOf(
             0.39286f, -0.25000f,  0.95238f, // FL: Left (+X in visualizer view), Front (+Z)
            -0.39286f, -0.25000f,  0.95238f, // FR: Right (-X in visualizer view), Front (+Z)
             0.46429f, -0.25000f, -1.02381f, // RL: Left (+X in visualizer view), Rear (-Z)
            -0.46429f, -0.25000f, -1.02381f, // RR: Right (-X in visualizer view), Rear (-Z)
             0.00000f,  0.09524f, -0.83333f  // FWD: Centerline, Rear (-Z), elevated
        )
        fun loadShader(type: Int, code: String): Int {
            return GLES30.glCreateShader(type).also { shader ->
                if (shader == 0) return@also
                GLES30.glShaderSource(shader, code)
                GLES30.glCompileShader(shader)
                val compiled = IntArray(1)
                GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
                if (compiled[0] == 0) {
                    Log.e(
                        "OrientationVisualizer",
                        "Shader Error: ${GLES30.glGetShaderInfoLog(shader)}"
                    )
                    GLES30.glDeleteShader(shader)
                }
            }
        }
    }

    protected inner class ModelRenderer : Renderer {
        private var pitch = 0f
        private var roll = 0f
        private var yaw = 0f
        private var tx = 0f
        private var ty = 0f
        private var tz = 0f
        private var modelScale = 1f
        private var modelAlpha = 1f

        private var eyeX = 0f
        private var eyeY = 0f
        private var eyeZ = -6f
        private var centerX = 0f
        private var centerY = 0f
        private var centerZ = 0f

        private var lightDir = floatArrayOf(0.2f, 1.0f, 1.5f)
        private var lightColor = floatArrayOf(1.0f, 1.0f, 1.0f)
        private var ambient = 0.65f

        private var model: GLESModel? = null
        private var pendingResId: Int? = null
        private var pendingMtlResId: Int? = null
        private var propellerModel: GLESModel? = null
        private var pendingPropResId: Int? = null
        private var pendingPropMtlResId: Int? = null
        private var pusherPropellerModel: GLESModel? = null
        private var pendingPusherPropResId: Int? = null
        private var pendingPusherPropMtlResId: Int? = null
        private val propAngles = FloatArray(5)
        @Volatile private var propellerMirrorMask = 0x06

        private var groundGridEnabled = true
        private var groundGrid: GLESGroundGrid? = null
        private var gridOffsetX = 0f
        private var gridOffsetZ = 0f
        private var droneX = 0f
        private var droneZ = 0f
        private var hoverAltitude = 0f

        private val vPMatrix = FloatArray(16)
        private val projectionMatrix = FloatArray(16)
        private val viewMatrix = FloatArray(16)

        fun setGroundGrid(gox: Float, goz: Float, dx: Float, dz: Float, hAlt: Float) {
            gridOffsetX = gox
            gridOffsetZ = goz
            droneX = dx
            droneZ = dz
            hoverAltitude = hAlt
        }

        fun setGroundGridEnabled(enabled: Boolean) {
            groundGridEnabled = enabled
        }

        fun setPendingModel(resId: Int, mtlResId: Int? = null) {
            synchronized(this) {
                pendingResId = resId
                pendingMtlResId = mtlResId
            }
        }

        fun setPendingPropeller(resId: Int, mtlResId: Int? = null) {
            synchronized(this) {
                pendingPropResId = resId
                pendingPropMtlResId = mtlResId
            }
        }

        fun setPendingPusherPropeller(resId: Int, mtlResId: Int? = null) {
            synchronized(this) {
                pendingPusherPropResId = resId
                pendingPusherPropMtlResId = mtlResId
            }
        }

        fun setMotorAngles(fl: Float, fr: Float, rl: Float, rr: Float, fwd: Float) {
            propAngles[0] = fl
            propAngles[1] = fr
            propAngles[2] = rl
            propAngles[3] = rr
            propAngles[4] = fwd
        }

        fun setPropellerMirrorMask(mask: Int) {
            propellerMirrorMask = mask
        }

        fun setRotation(p: Float, r: Float, y: Float) {
            pitch = p
            roll = r
            yaw = y
        }

        fun setTranslation(x: Float, y: Float, z: Float) {
            tx = x
            ty = y
            tz = z
        }

        fun setScale(s: Float) {
            modelScale = s
        }

        fun setAlpha(a: Float) {
            modelAlpha = a
        }

        fun setCamera(ex: Float, ey: Float, ez: Float, cx: Float, cy: Float, cz: Float) {
            eyeX = ex
            eyeY = ey
            eyeZ = ez
            centerX = cx
            centerY = cy
            centerZ = cz
        }

        fun setLighting(dir: FloatArray?, color: FloatArray?, amb: Float?) {
            dir?.let { lightDir = it }
            color?.let { lightColor = it }
            amb?.let { ambient = it }
        }

        override fun onSurfaceCreated(unused: GL10, config: EGLConfig) {
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            groundGrid = GLESGroundGrid()
        }

        private inner class PendingLoad(
            val res: Int?, val mtl: Int?,
            val prop: Int?, val propMtl: Int?,
            val pusher: Int?, val pusherMtl: Int?
        )

        override fun onDrawFrame(unused: GL10) {
            val pending = synchronized(this) {
                val p = PendingLoad(
                    pendingResId, pendingMtlResId,
                    pendingPropResId, pendingPropMtlResId,
                    pendingPusherPropResId, pendingPusherPropMtlResId
                )
                pendingResId = null; pendingMtlResId = null
                pendingPropResId = null; pendingPropMtlResId = null
                pendingPusherPropResId = null; pendingPusherPropMtlResId = null
                p
            }

            if (pending.res != null) {
                try {
                    val objStream = context.resources.openRawResource(pending.res)
                    val mtlStream = if (pending.mtl != null && pending.mtl != 0) {
                        context.resources.openRawResource(pending.mtl)
                    } else null

                    model = GLESModel(objStream, mtlStream)
                } catch (e: Exception) {
                    Log.e("OrientationVisualizer", "Failed to load model: ${e.message}")
                }
            }

            if (pending.prop != null) {
                try {
                    val propObjStream = context.resources.openRawResource(pending.prop)
                    val propMtlStream = if (pending.propMtl != null && pending.propMtl != 0) {
                        context.resources.openRawResource(pending.propMtl)
                    } else null

                    propellerModel = GLESModel(
                        propObjStream,
                        propMtlStream,
                        isCentered = true,
                        customScale = model?.scaleFactor
                    )
                } catch (e: Exception) {
                    Log.e("OrientationVisualizer", "Failed to load propeller: ${e.message}")
                }
            }

            if (pending.pusher != null) {
                try {
                    val pusherStream = context.resources.openRawResource(pending.pusher)
                    val pusherMtl = if (pending.pusherMtl != null && pending.pusherMtl != 0) {
                        context.resources.openRawResource(pending.pusherMtl)
                    } else null

                    pusherPropellerModel = GLESModel(
                        pusherStream,
                        pusherMtl,
                        isCentered = true,
                        customScale = model?.scaleFactor
                    )
                } catch (e: Exception) {
                    Log.e("OrientationVisualizer", "Failed to load pusher propeller: ${e.message}")
                }
            }

            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            // Setup Camera
            Matrix.setLookAtM(
                viewMatrix,
                0,
                eyeX,
                eyeY,
                eyeZ,
                centerX,
                centerY,
                centerZ,
                0f,
                1.0f,
                0.0f
            )
            Matrix.multiplyMM(vPMatrix, 0, projectionMatrix, 0, viewMatrix, 0)

            // Draw Ground Grid if enabled (depth write disabled so translucent grid blends seamlessly)
            if (groundGridEnabled) {
                val floorY = (model?.minYNormalized ?: -0.357f) * modelScale
                GLES30.glDepthMask(false)
                groundGrid?.draw(
                    vPMatrix,
                    floorY,
                    gridOffsetX,
                    gridOffsetZ,
                    droneX,
                    droneZ,
                    hoverAltitude,
                    modelAlpha
                )
                GLES30.glDepthMask(true)
            }

            val currentModel = model ?: return

            // Apply Transformations (T * R * S)
            val modelMatrix = FloatArray(16)
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, tx, ty, tz)
            Matrix.rotateM(modelMatrix, 0, yaw, 0f, 1f, 0f)
            Matrix.rotateM(modelMatrix, 0, pitch, 1f, 0f, 0f)
            Matrix.rotateM(modelMatrix, 0, roll, 0f, 0f, 1f)
            Matrix.scaleM(modelMatrix, 0, modelScale, modelScale, modelScale)

            val mvpMatrix = FloatArray(16)
            Matrix.multiplyMM(mvpMatrix, 0, vPMatrix, 0, modelMatrix, 0)
            currentModel.draw(mvpMatrix, modelMatrix, modelAlpha, lightDir, lightColor, ambient)

            // Draw 4 Quad Lift Propellers (FL, FR, RL, RR)
            val currentProp = propellerModel
            val propMatrix = FloatArray(16)
            val propMvpMatrix = FloatArray(16)

            if (currentProp != null) {
                for (i in 0 until 4) {
                    System.arraycopy(modelMatrix, 0, propMatrix, 0, 16)
                    Matrix.translateM(
                        propMatrix, 0,
                        MOTOR_POSITIONS[i * 3],
                        MOTOR_POSITIONS[i * 3 + 1],
                        MOTOR_POSITIONS[i * 3 + 2]
                    )
                    if (propellerMirrorMask and (1 shl i) != 0) {
                        Matrix.scaleM(propMatrix, 0, -1f, 1f, 1f)
                    }
                    Matrix.rotateM(propMatrix, 0, propAngles[i], 0f, 1f, 0f)
                    Matrix.multiplyMM(propMvpMatrix, 0, vPMatrix, 0, propMatrix, 0)
                    currentProp.draw(propMvpMatrix, propMatrix, modelAlpha, lightDir, lightColor, ambient)
                }
            }

            // 1 Forward Thruster (Pusher at rear, scaled 0.48x, oriented along Z)
            val pusherModel = pusherPropellerModel ?: currentProp
            if (pusherModel != null) {
                val blackOverride = if (pusherPropellerModel == null) {
                    floatArrayOf(0.12f, 0.12f, 0.14f, 1.0f) // Matte carbon black for pusher when sharing mesh
                } else null

                System.arraycopy(modelMatrix, 0, propMatrix, 0, 16)
                Matrix.translateM(
                    propMatrix, 0,
                    MOTOR_POSITIONS[12],
                    MOTOR_POSITIONS[13],
                    MOTOR_POSITIONS[14]
                )
                val fwdScale = 0.48f
                Matrix.scaleM(propMatrix, 0, fwdScale, fwdScale, fwdScale)
                Matrix.rotateM(propMatrix, 0, 90f, 1f, 0f, 0f)
                Matrix.rotateM(propMatrix, 0, propAngles[4], 0f, 1f, 0f)
                Matrix.multiplyMM(propMvpMatrix, 0, vPMatrix, 0, propMatrix, 0)
                pusherModel.draw(propMvpMatrix, propMatrix, modelAlpha, lightDir, lightColor, ambient, blackOverride)
            }
        }

        override fun onSurfaceChanged(unused: GL10, width: Int, height: Int) {
            GLES30.glViewport(0, 0, width, height)
            val ratio = width.toFloat() / height.toFloat()
            val near = 0.5f
            val far = 100f
            Matrix.frustumM(projectionMatrix, 0, -ratio * near, ratio * near, -near, near, near, far)
        }
    }

    protected class GLESModel(
        objStream: InputStream? = null,
        mtlStream: InputStream? = null,
        private val isCentered: Boolean = false,
        private val customScale: Float? = null
    ) {
        var scaleFactor: Float = 1.0f
            private set
        var minYNormalized: Float = -0.357f
            private set
        companion object {
            private const val VERTEX_SHADER =
                "#version 300 es\n" +
                        "uniform mat4 uMVPMatrix;\n" +
                        "uniform mat4 uModelMatrix;\n" +
                        "in vec4 vPosition;\n" +
                        "in vec4 vColor;\n" +
                        "in vec3 vNormal;\n" +
                        "out vec4 vVaryingColor;\n" +
                        "out vec3 vTransformedNormal;\n" +
                        "void main() {\n" +
                        "  gl_Position = uMVPMatrix * vPosition;\n" +
                        "  vVaryingColor = vColor;\n" +
                        "  vTransformedNormal = mat3(uModelMatrix) * vNormal;\n" +
                        "}\n"

            private const val FRAGMENT_SHADER =
                "#version 300 es\n" +
                        "precision mediump float;\n" +
                        "uniform float uAlpha;\n" +
                        "uniform vec3 uLightDir;\n" +
                        "uniform vec3 uLightColor;\n" +
                        "uniform float uAmbient;\n" +
                        "uniform vec4 uColorOverride;\n" +
                        "in vec4 vVaryingColor;\n" +
                        "in vec3 vTransformedNormal;\n" +
                        "out vec4 fragColor;\n" +
                        "void main() {\n" +
                        "  vec3 normal = normalize(vTransformedNormal);\n" +
                        "  float diffuse = max(dot(normal, normalize(uLightDir)), 0.0);\n" +
                        "  vec4 baseCol = uColorOverride.a > 0.0 ? uColorOverride : vVaryingColor;\n" +
                        "  vec3 finalColor = baseCol.rgb * (diffuse * uLightColor + uAmbient);\n" +
                        "  fragColor = vec4(finalColor, baseCol.a * uAlpha);\n" +
                        "}\n"
        }

        private lateinit var vertexBuffer: FloatBuffer
        private lateinit var colorBuffer: FloatBuffer
        private lateinit var normalBuffer: FloatBuffer
        private lateinit var drawListBuffer: IntBuffer

        private var program = 0
        private var drawCount = 0
        private var vaoId = 0

        private val materials = mutableMapOf<String, FloatArray>()

        init {
            if (objStream != null) {
                parseObj(objStream, mtlStream)
            } else {
                initDefaultCube()
            }

            val vertexShader = loadShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fragmentShader = loadShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

            if (vertexShader != 0 && fragmentShader != 0) {
                program = GLES30.glCreateProgram().also {
                    GLES30.glAttachShader(it, vertexShader)
                    GLES30.glAttachShader(it, fragmentShader)
                    GLES30.glLinkProgram(it)
                }
                setupVao()
            }
        }

        private fun setupVao() {
            val vao = IntArray(1)
            GLES30.glGenVertexArrays(1, vao, 0)
            vaoId = vao[0]
            GLES30.glBindVertexArray(vaoId)

            val vbo = IntArray(3)
            GLES30.glGenBuffers(3, vbo, 0)

            // Vertices
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                vertexBuffer.capacity() * 4,
                vertexBuffer,
                GLES30.GL_STATIC_DRAW
            )
            val posHandle = GLES30.glGetAttribLocation(program, "vPosition")
            GLES30.glEnableVertexAttribArray(posHandle)
            GLES30.glVertexAttribPointer(posHandle, 3, GLES30.GL_FLOAT, false, 0, 0)

            // Colors
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[1])
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                colorBuffer.capacity() * 4,
                colorBuffer,
                GLES30.GL_STATIC_DRAW
            )
            val colHandle = GLES30.glGetAttribLocation(program, "vColor")
            GLES30.glEnableVertexAttribArray(colHandle)
            GLES30.glVertexAttribPointer(colHandle, 4, GLES30.GL_FLOAT, false, 0, 0)

            // Normals
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[2])
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                normalBuffer.capacity() * 4,
                normalBuffer,
                GLES30.GL_STATIC_DRAW
            )
            val normalHandle = GLES30.glGetAttribLocation(program, "vNormal")
            GLES30.glEnableVertexAttribArray(normalHandle)
            GLES30.glVertexAttribPointer(normalHandle, 3, GLES30.GL_FLOAT, false, 0, 0)

            // Indices
            val ibo = IntArray(1)
            GLES30.glGenBuffers(1, ibo, 0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo[0])
            GLES30.glBufferData(
                GLES30.GL_ELEMENT_ARRAY_BUFFER,
                drawListBuffer.capacity() * 4,
                drawListBuffer,
                GLES30.GL_STATIC_DRAW
            )

            GLES30.glBindVertexArray(0)
        }

        private fun initDefaultCube() {
            val coords = floatArrayOf(
                -1f, 1f, 1f,  -1f, -1f, 1f,   1f, -1f, 1f,   1f, 1f, 1f,
                -1f, 1f, -1f, -1f, -1f, -1f,  1f, -1f, -1f,  1f, 1f, -1f
            )
            val colors = floatArrayOf(
                1f, 0f, 0f, 1f,  0f, 1f, 0f, 1f,  0f, 0f, 1f, 1f,  1f, 1f, 0f, 1f,
                1f, 0f, 1f, 1f,  0f, 1f, 1f, 1f,  1f, 1f, 1f, 1f,  .5f, .5f, .5f, 1f
            )
            val order = intArrayOf(
                0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7, 4, 0, 3, 4, 3, 7, 5, 1,
                2, 5, 2, 6, 4, 5, 1, 4, 1, 0, 3, 2, 6, 3, 6, 7
            )
            setupBuffers(coords, colors, order)
        }

        private fun parseMtl(inputStream: InputStream) {
            var currentMtlName = ""
            try {
                inputStream.bufferedReader().use { reader ->
                    val parts = ArrayList<String>(8)
                    reader.forEachLine { line ->
                        parseLineFast(line, parts)
                        if (parts.size < 2) return@forEachLine

                        when (parts[0].lowercase(Locale.ROOT)) {
                            "newmtl" -> {
                                currentMtlName = parts[1]
                            }
                            "kd" -> if (parts.size >= 4 && currentMtlName.isNotEmpty()) {
                                val r = parts[1].toFloatOrNull() ?: 0.85f
                                val g = parts[2].toFloatOrNull() ?: 0.85f
                                val b = parts[3].toFloatOrNull() ?: 0.85f
                                materials[currentMtlName] = floatArrayOf(r, g, b, 1.0f)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("OrientationVisualizer", "MTL Parse error: ${e.message}")
            }
        }

        private fun parseLineFast(line: String, parts: ArrayList<String>) {
            parts.clear()
            var i = 0
            val len = line.length
            while (i < len) {
                while (i < len && line[i] <= ' ') i++
                if (i >= len) break
                if (line[i] == '#') break
                val start = i
                while (i < len && line[i] > ' ') i++
                parts.add(line.substring(start, i))
            }
        }

        private fun parseObj(objStream: InputStream, mtlStream: InputStream? = null) {
            if (mtlStream != null) {
                parseMtl(mtlStream)
            }

            class PrimitiveFloatList(initialCapacity: Int = 30000) {
                var data = FloatArray(initialCapacity)
                var size = 0

                fun add(v: Float) {
                    if (size == data.size) {
                        data = data.copyOf(data.size * 2)
                    }
                    data[size++] = v
                }

                fun toFloatArray(): FloatArray = data.copyOf(size)
            }

            val rawPositions = PrimitiveFloatList(60000)
            val rawVertexColors = PrimitiveFloatList(1000)

            val finalPositions = PrimitiveFloatList(60000)
            val finalColors = PrimitiveFloatList(80000)

            var currentMtlColor = if (isCentered) {
                floatArrayOf(0.05f, 1.00f, 0.35f, 1.0f) // Vibrant Neon Green for propellers
            } else {
                floatArrayOf(0.96f, 0.96f, 0.96f, 1.0f) // Clean Full White for hull body
            }

            try {
                objStream.bufferedReader().use { reader ->
                    val parts = ArrayList<String>(16)
                    reader.forEachLine { line ->
                        parseLineFast(line, parts)
                        if (parts.size < 2) return@forEachLine

                        when (parts[0].lowercase(Locale.ROOT)) {
                            "newmtl" -> {
                                val mtlName = parts[1]
                                materials[mtlName]?.let { currentMtlColor = it }
                            }
                            "kd" -> if (parts.size >= 4) {
                                val r = parts[1].toFloatOrNull() ?: 0.85f
                                val g = parts[2].toFloatOrNull() ?: 0.85f
                                val b = parts[3].toFloatOrNull() ?: 0.85f
                                currentMtlColor = floatArrayOf(r, g, b, 1.0f)
                            }
                            "usemtl" -> if (parts.size >= 2) {
                                val mtlName = parts[1]
                                materials[mtlName]?.let { currentMtlColor = it }
                            }
                            "v" -> if (parts.size >= 4) {
                                val x = parts[1].toFloatOrNull() ?: return@forEachLine
                                val y = parts[2].toFloatOrNull() ?: return@forEachLine
                                val z = parts[3].toFloatOrNull() ?: return@forEachLine
                                rawPositions.add(x); rawPositions.add(y); rawPositions.add(z)

                                if (parts.size >= 7) {
                                    val r = parts[4].toFloatOrNull() ?: 0.85f
                                    val g = parts[5].toFloatOrNull() ?: 0.85f
                                    val b = parts[6].toFloatOrNull() ?: 0.85f
                                    val a = if (parts.size >= 8) parts[7].toFloatOrNull() ?: 1.0f else 1.0f
                                    rawVertexColors.add(r); rawVertexColors.add(g); rawVertexColors.add(b); rawVertexColors.add(a)
                                }
                            }

                            "f" -> if (parts.size >= 4) {
                                val totalVertices = rawPositions.size / 3
                                if (totalVertices == 0) return@forEachLine

                                val faceIndices = ArrayList<Int>(parts.size - 1)
                                for (p in 1 until parts.size) {
                                    val token = parts[p].split("/")[0]
                                    val rawIdx = token.toIntOrNull() ?: continue
                                    val zeroBased = if (rawIdx > 0) rawIdx - 1 else if (rawIdx < 0) totalVertices + rawIdx else continue
                                    if (zeroBased in 0 until totalVertices) {
                                        faceIndices.add(zeroBased)
                                    }
                                }

                                for (i in 1 until faceIndices.size - 1) {
                                    val idxs = intArrayOf(faceIndices[0], faceIndices[i], faceIndices[i + 1])
                                    for (idx in idxs) {
                                        finalPositions.add(rawPositions.data[idx * 3])
                                        finalPositions.add(rawPositions.data[idx * 3 + 1])
                                        finalPositions.add(rawPositions.data[idx * 3 + 2])

                                        if (rawVertexColors.size >= (idx + 1) * 4) {
                                            finalColors.add(rawVertexColors.data[idx * 4])
                                            finalColors.add(rawVertexColors.data[idx * 4 + 1])
                                            finalColors.add(rawVertexColors.data[idx * 4 + 2])
                                            finalColors.add(rawVertexColors.data[idx * 4 + 3])
                                        } else {
                                            finalColors.add(currentMtlColor[0])
                                            finalColors.add(currentMtlColor[1])
                                            finalColors.add(currentMtlColor[2])
                                            finalColors.add(currentMtlColor[3])
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("OrientationVisualizer", "OBJ Parse error: ${e.message}")
            }

            // Fallback for models exported as raw triangle vertex streams without explicit 'f' face indices
            if (finalPositions.size < 9) {
                if (rawPositions.size >= 9) {
                    val count = (rawPositions.size / 9) * 9
                    for (i in 0 until count step 3) {
                        finalPositions.add(rawPositions.data[i])
                        finalPositions.add(rawPositions.data[i + 1])
                        finalPositions.add(rawPositions.data[i + 2])

                        val vertIdx = i / 3
                        if (rawVertexColors.size >= (vertIdx + 1) * 4) {
                            finalColors.add(rawVertexColors.data[vertIdx * 4])
                            finalColors.add(rawVertexColors.data[vertIdx * 4 + 1])
                            finalColors.add(rawVertexColors.data[vertIdx * 4 + 2])
                            finalColors.add(rawVertexColors.data[vertIdx * 4 + 3])
                        } else {
                            finalColors.add(currentMtlColor[0])
                            finalColors.add(currentMtlColor[1])
                            finalColors.add(currentMtlColor[2])
                            finalColors.add(currentMtlColor[3])
                        }
                    }
                }
            }

            if (finalPositions.size < 9 || finalPositions.size % 9 != 0) {
                initDefaultCube()
                return
            }

            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE

            for (i in 0 until finalPositions.size step 3) {
                val x = finalPositions.data[i]
                val y = finalPositions.data[i + 1]
                val z = finalPositions.data[i + 2]
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
            }

            val centerX = if (isCentered) 0f else (minX + maxX) / 2f
            val centerY = if (isCentered) 0f else (minY + maxY) / 2f
            val centerZ = if (isCentered) 0f else (minZ + maxZ) / 2f
            val maxDim = maxOf(maxX - minX, maxOf(maxY - minY, maxZ - minZ))
            val computedScale = customScale ?: if (maxDim != 0f) 3.0f / maxDim else 1.0f
            scaleFactor = computedScale
            minYNormalized = (minY - centerY) * computedScale

            val vertexCount = finalPositions.size / 3
            val normalized = FloatArray(finalPositions.size)
            for (i in 0 until finalPositions.size step 3) {
                normalized[i] = (finalPositions.data[i] - centerX) * computedScale
                normalized[i + 1] = (finalPositions.data[i + 1] - centerY) * computedScale
                normalized[i + 2] = (finalPositions.data[i + 2] - centerZ) * computedScale
            }

            val indices = IntArray(vertexCount) { it }
            setupBuffers(normalized, finalColors.toFloatArray(), indices)
        }

        private fun setupBuffers(coords: FloatArray, colors: FloatArray, order: IntArray) {
            drawCount = order.size

            // Calculate Normals
            val normals = FloatArray(coords.size)
            for (i in 0 until order.size - 2 step 3) {
                val idx1 = order[i]
                val idx2 = order[i + 1]
                val idx3 = order[i + 2]

                val i1 = idx1 * 3
                val i2 = idx2 * 3
                val i3 = idx3 * 3

                if (i1 + 2 < coords.size && i2 + 2 < coords.size && i3 + 2 < coords.size) {
                    val v1x = coords[i1]; val v1y = coords[i1 + 1]; val v1z = coords[i1 + 2]
                    val v2x = coords[i2]; val v2y = coords[i2 + 1]; val v2z = coords[i2 + 2]
                    val v3x = coords[i3]; val v3y = coords[i3 + 1]; val v3z = coords[i3 + 2]

                    val ax = v2x - v1x; val ay = v2y - v1y; val az = v2z - v1z
                    val bx = v3x - v1x; val by = v3y - v1y; val bz = v3z - v1z

                    val nx = ay * bz - az * by
                    val ny = az * bx - ax * bz
                    val nz = ax * by - ay * bx

                    normals[i1] += nx; normals[i1 + 1] += ny; normals[i1 + 2] += nz
                    normals[i2] += nx; normals[i2 + 1] += ny; normals[i2 + 2] += nz
                    normals[i3] += nx; normals[i3 + 1] += ny; normals[i3 + 2] += nz
                }
            }

            val maxNormalIdx = normals.size - 2
            for (i in 0 until maxNormalIdx step 3) {
                val nx = normals[i]
                val ny = normals[i + 1]
                val nz = normals[i + 2]
                val length = sqrt(nx * nx + ny * ny + nz * nz)
                if (length > 0f) {
                    normals[i] /= length
                    normals[i + 1] /= length
                    normals[i + 2] /= length
                }
            }

            vertexBuffer = ByteBuffer.allocateDirect(coords.size * 4).run {
                order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(coords).position(0) }
            }
            colorBuffer = ByteBuffer.allocateDirect(colors.size * 4).run {
                order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(colors).position(0) }
            }
            normalBuffer = ByteBuffer.allocateDirect(normals.size * 4).run {
                order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(normals).position(0) }
            }
            drawListBuffer = ByteBuffer.allocateDirect(order.size * 4).run {
                order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(order).position(0) }
            }
        }

        fun draw(
            mvpMatrix: FloatArray,
            modelMatrix: FloatArray,
            alpha: Float,
            lightDir: FloatArray,
            lightColor: FloatArray,
            ambient: Float,
            colorOverride: FloatArray? = null
        ) {
            if (program == 0 || drawCount == 0 || vaoId == 0) return
            GLES30.glUseProgram(program)

            val mvpHandle = GLES30.glGetUniformLocation(program, "uMVPMatrix")
            GLES30.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)

            val modelHandle = GLES30.glGetUniformLocation(program, "uModelMatrix")
            GLES30.glUniformMatrix4fv(modelHandle, 1, false, modelMatrix, 0)

            val alphaHandle = GLES30.glGetUniformLocation(program, "uAlpha")
            GLES30.glUniform1f(alphaHandle, alpha)

            val lightDirHandle = GLES30.glGetUniformLocation(program, "uLightDir")
            GLES30.glUniform3fv(lightDirHandle, 1, lightDir, 0)

            val lightColorHandle = GLES30.glGetUniformLocation(program, "uLightColor")
            GLES30.glUniform3fv(lightColorHandle, 1, lightColor, 0)

            val ambientHandle = GLES30.glGetUniformLocation(program, "uAmbient")
            GLES30.glUniform1f(ambientHandle, ambient)

            val colorOverrideHandle = GLES30.glGetUniformLocation(program, "uColorOverride")
            if (colorOverride != null && colorOverride.size >= 4) {
                GLES30.glUniform4fv(colorOverrideHandle, 1, colorOverride, 0)
            } else {
                GLES30.glUniform4f(colorOverrideHandle, 0f, 0f, 0f, 0f)
            }

            GLES30.glBindVertexArray(vaoId)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, drawCount, GLES30.GL_UNSIGNED_INT, 0)
            GLES30.glBindVertexArray(0)
        }
    }

    protected class GLESGroundGrid {
        companion object {
            private const val GRID_PLANE_SIZE = 40f

            private const val VERTEX_SHADER =
                "#version 300 es\n" +
                        "uniform mat4 uVPMatrix;\n" +
                        "uniform mat4 uModelMatrix;\n" +
                        "in vec3 vPosition;\n" +
                        "out vec3 vWorldPos;\n" +
                        "void main() {\n" +
                        "  vec4 worldPos = uModelMatrix * vec4(vPosition, 1.0);\n" +
                        "  vWorldPos = worldPos.xyz;\n" +
                        "  gl_Position = uVPMatrix * worldPos;\n" +
                        "}\n"

            private const val FRAGMENT_SHADER =
                "#version 300 es\n" +
                        "precision highp float;\n" +
                        "uniform vec2 uGridOffset;\n" +
                        "uniform vec2 uDronePos;\n" +
                        "uniform float uHoverAltitude;\n" +
                        "uniform float uGlobalAlpha;\n" +
                        "in vec3 vWorldPos;\n" +
                        "out vec4 fragColor;\n" +
                        "float grid(vec2 pos, float cellSize, float lineWidth) {\n" +
                        "  vec2 coord = pos / cellSize;\n" +
                        "  vec2 gridLine = abs(fract(coord - 0.5) - 0.5) / fwidth(coord);\n" +
                        "  float line = min(gridLine.x, gridLine.y);\n" +
                        "  return 1.0 - min(line / lineWidth, 1.0);\n" +
                        "}\n" +
                        "void main() {\n" +
                        "  float distFromDrone = length(vWorldPos.xz - uDronePos);\n" +
                        "  float maxDist = 28.0;\n" +
                        "  float fade = clamp(1.0 - (distFromDrone / maxDist), 0.0, 1.0);\n" +
                        "  fade = smoothstep(0.0, 1.0, fade);\n" +
                        "  if (fade <= 0.005) discard;\n" +
                        "  vec2 floorPos = vWorldPos.xz + uGridOffset;\n" +
                        "  float minor = grid(floorPos, 1.0, 1.8);\n" +
                        "  float major = grid(floorPos, 5.0, 2.6);\n" +
                        "  vec3 minorColor = vec3(0.12, 0.42, 0.60);\n" +
                        "  vec3 majorColor = vec3(0.15, 0.88, 1.0);\n" +
                        "  vec3 color = mix(minorColor, majorColor, major);\n" +
                        "  float gridAlpha = max(minor * 0.65, major * 0.92);\n" +
                        "  float distToOrigin = length(floorPos);\n" +
                        "  float ring = 1.0 - smoothstep(0.0, 0.12, abs(distToOrigin - 1.8));\n" +
                        "  float isCross = (abs(floorPos.x) < 0.9 && abs(floorPos.y) < 0.08) || " +
                        "(abs(floorPos.y) < 0.9 && abs(floorPos.x) < 0.08) ? 1.0 : 0.0;\n" +
                        "  float launchPad = max(ring, isCross * 0.8);\n" +
                        "  if (launchPad > 0.0) {\n" +
                        "    color = mix(color, vec3(0.25, 0.95, 1.0), launchPad);\n" +
                        "    gridAlpha = max(gridAlpha, launchPad * 0.95);\n" +
                        "  }\n" +
                        "  float shadowRadius = 1.2 + uHoverAltitude * 0.8;\n" +
                        "  float shadowShape = 1.0 - smoothstep(0.0, shadowRadius, distFromDrone);\n" +
                        "  float shadowAlpha = shadowShape * clamp(0.60 - uHoverAltitude * 0.18, 0.0, 0.60);\n" +
                        "  color = color * (1.0 - shadowAlpha * 0.75);\n" +
                        "  float finalAlpha = (gridAlpha * (1.0 - shadowAlpha) + shadowAlpha * 0.7) * fade * uGlobalAlpha;\n" +
                        "  fragColor = vec4(color, finalAlpha);\n" +
                        "}\n"
        }

        private var program = 0
        private var vaoId = 0
        private var vertexBuffer: FloatBuffer? = null
        private val modelMatrix = FloatArray(16)

        init {
            val s = GRID_PLANE_SIZE
            val vertices = floatArrayOf(
                -s, 0f, -s,
                 s, 0f, -s,
                 s, 0f,  s,
                -s, 0f, -s,
                 s, 0f,  s,
                -s, 0f,  s
            )

            vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4).run {
                order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                    put(vertices)
                    position(0)
                }
            }

            val vertexShader = loadShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fragmentShader = loadShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

            if (vertexShader != 0 && fragmentShader != 0) {
                program = GLES30.glCreateProgram().also {
                    GLES30.glAttachShader(it, vertexShader)
                    GLES30.glAttachShader(it, fragmentShader)
                    GLES30.glLinkProgram(it)
                }

                val vao = IntArray(1)
                GLES30.glGenVertexArrays(1, vao, 0)
                vaoId = vao[0]
                GLES30.glBindVertexArray(vaoId)

                val vbo = IntArray(1)
                GLES30.glGenBuffers(1, vbo, 0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
                GLES30.glBufferData(
                    GLES30.GL_ARRAY_BUFFER,
                    vertices.size * 4,
                    vertexBuffer,
                    GLES30.GL_STATIC_DRAW
                )

                val posHandle = GLES30.glGetAttribLocation(program, "vPosition")
                GLES30.glEnableVertexAttribArray(posHandle)
                GLES30.glVertexAttribPointer(posHandle, 3, GLES30.GL_FLOAT, false, 0, 0)

                GLES30.glBindVertexArray(0)
            }
        }

        fun draw(
            vpMatrix: FloatArray,
            floorY: Float,
            gridOffsetX: Float,
            gridOffsetZ: Float,
            droneX: Float,
            droneZ: Float,
            hoverAltitude: Float,
            globalAlpha: Float
        ) {
            if (program == 0 || vaoId == 0) return

            GLES30.glUseProgram(program)

            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, 0f, floorY, 0f)

            val vpHandle = GLES30.glGetUniformLocation(program, "uVPMatrix")
            GLES30.glUniformMatrix4fv(vpHandle, 1, false, vpMatrix, 0)

            val modelHandle = GLES30.glGetUniformLocation(program, "uModelMatrix")
            GLES30.glUniformMatrix4fv(modelHandle, 1, false, modelMatrix, 0)

            val offsetHandle = GLES30.glGetUniformLocation(program, "uGridOffset")
            GLES30.glUniform2f(offsetHandle, gridOffsetX, gridOffsetZ)

            val dronePosHandle = GLES30.glGetUniformLocation(program, "uDronePos")
            GLES30.glUniform2f(dronePosHandle, droneX, droneZ)

            val hoverAltHandle = GLES30.glGetUniformLocation(program, "uHoverAltitude")
            GLES30.glUniform1f(hoverAltHandle, hoverAltitude)

            val alphaHandle = GLES30.glGetUniformLocation(program, "uGlobalAlpha")
            GLES30.glUniform1f(alphaHandle, globalAlpha)

            GLES30.glBindVertexArray(vaoId)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
            GLES30.glBindVertexArray(0)
        }
    }
}
