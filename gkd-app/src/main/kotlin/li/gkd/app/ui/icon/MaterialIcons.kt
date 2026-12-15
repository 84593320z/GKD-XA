/*
 * Copyright The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * Adapted from the AndroidX Compose Material Icons 1.7.8 Android artifacts.
 * Notifications comes from material-icons-core, the other icons from material-icons-extended.
 * The original vector names, dimensions, mirroring, path order and drawing commands are retained.
 */
package li.gkd.app.ui.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

private fun materialIcon(
    name: String,
    autoMirror: Boolean = false,
    paths: ImageVector.Builder.() -> Unit,
): ImageVector = ImageVector.Builder(
    name = name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
    autoMirror = autoMirror,
).apply(paths).build()

private fun ImageVector.Builder.materialPath(nodes: PathBuilder.() -> Unit) {
    path(
        fill = SolidColor(Color.Black),
        strokeLineWidth = 1f,
        strokeLineJoin = StrokeJoin.Bevel,
        strokeLineMiter = 1f,
    ) { nodes() }
}

internal val AutoMode: ImageVector by lazy {
    materialIcon("Outlined.AutoMode") {
        materialPath {
            moveTo(19.03f, 3.56f)
            curveToRelative(-1.67f, -1.39f, -3.74f, -2.3f, -6.03f, -2.51f)
            verticalLineToRelative(2.01f)
            curveToRelative(1.73f, 0.19f, 3.31f, 0.88f, 4.61f, 1.92f)
            lineTo(19.03f, 3.56f)
            close()
        }
        materialPath {
            moveTo(11f, 3.06f)
            verticalLineTo(1.05f)
            curveTo(8.71f, 1.25f, 6.64f, 2.17f, 4.97f, 3.56f)
            lineToRelative(1.42f, 1.42f)
            curveTo(7.69f, 3.94f, 9.27f, 3.25f, 11f, 3.06f)
            close()
        }
        materialPath {
            moveTo(4.98f, 6.39f)
            lineTo(3.56f, 4.97f)
            curveTo(2.17f, 6.64f, 1.26f, 8.71f, 1.05f, 11f)
            horizontalLineToRelative(2.01f)
            curveTo(3.25f, 9.27f, 3.94f, 7.69f, 4.98f, 6.39f)
            close()
        }
        materialPath {
            moveTo(20.94f, 11f)
            horizontalLineToRelative(2.01f)
            curveToRelative(-0.21f, -2.29f, -1.12f, -4.36f, -2.51f, -6.03f)
            lineToRelative(-1.42f, 1.42f)
            curveTo(20.06f, 7.69f, 20.75f, 9.27f, 20.94f, 11f)
            close()
        }
        materialPath {
            moveTo(7f, 12f)
            lineToRelative(3.44f, 1.56f)
            lineToRelative(1.56f, 3.44f)
            lineToRelative(1.56f, -3.44f)
            lineToRelative(3.44f, -1.56f)
            lineToRelative(-3.44f, -1.56f)
            lineToRelative(-1.56f, -3.44f)
            lineToRelative(-1.56f, 3.44f)
            close()
        }
        materialPath {
            moveTo(12f, 21f)
            curveToRelative(-3.11f, 0f, -5.85f, -1.59f, -7.46f, -4f)
            horizontalLineTo(7f)
            verticalLineToRelative(-2f)
            horizontalLineTo(1f)
            verticalLineToRelative(6f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(-2.7f)
            curveToRelative(1.99f, 2.84f, 5.27f, 4.7f, 9f, 4.7f)
            curveToRelative(4.87f, 0f, 9f, -3.17f, 10.44f, -7.56f)
            lineToRelative(-1.96f, -0.45f)
            curveTo(19.25f, 18.48f, 15.92f, 21f, 12f, 21f)
            close()
        }
    }
}

internal val BrightnessAuto: ImageVector by lazy {
    materialIcon("Outlined.BrightnessAuto") {
        materialPath {
            moveTo(11f, 7f)
            lineToRelative(-3.2f, 9f)
            horizontalLineToRelative(1.9f)
            lineToRelative(0.7f, -2f)
            horizontalLineToRelative(3.2f)
            lineToRelative(0.7f, 2f)
            horizontalLineToRelative(1.9f)
            lineTo(13f, 7f)
            horizontalLineToRelative(-2f)
            close()
            moveTo(10.85f, 12.65f)
            lineTo(12f, 9f)
            lineToRelative(1.15f, 3.65f)
            horizontalLineToRelative(-2.3f)
            close()
            moveTo(20f, 8.69f)
            lineTo(20f, 4f)
            horizontalLineToRelative(-4.69f)
            lineTo(12f, 0.69f)
            lineTo(8.69f, 4f)
            lineTo(4f, 4f)
            verticalLineToRelative(4.69f)
            lineTo(0.69f, 12f)
            lineTo(4f, 15.31f)
            lineTo(4f, 20f)
            horizontalLineToRelative(4.69f)
            lineTo(12f, 23.31f)
            lineTo(15.31f, 20f)
            lineTo(20f, 20f)
            verticalLineToRelative(-4.69f)
            lineTo(23.31f, 12f)
            lineTo(20f, 8.69f)
            close()
            moveTo(18f, 14.48f)
            lineTo(18f, 18f)
            horizontalLineToRelative(-3.52f)
            lineTo(12f, 20.48f)
            lineTo(9.52f, 18f)
            lineTo(6f, 18f)
            verticalLineToRelative(-3.52f)
            lineTo(3.52f, 12f)
            lineTo(6f, 9.52f)
            lineTo(6f, 6f)
            horizontalLineToRelative(3.52f)
            lineTo(12f, 3.52f)
            lineTo(14.48f, 6f)
            lineTo(18f, 6f)
            verticalLineToRelative(3.52f)
            lineTo(20.48f, 12f)
            lineTo(18f, 14.48f)
            close()
        }
    }
}

internal val DarkMode: ImageVector by lazy {
    materialIcon("Outlined.DarkMode") {
        materialPath {
            moveTo(9.37f, 5.51f)
            curveTo(9.19f, 6.15f, 9.1f, 6.82f, 9.1f, 7.5f)
            curveToRelative(0f, 4.08f, 3.32f, 7.4f, 7.4f, 7.4f)
            curveToRelative(0.68f, 0f, 1.35f, -0.09f, 1.99f, -0.27f)
            curveTo(17.45f, 17.19f, 14.93f, 19f, 12f, 19f)
            curveToRelative(-3.86f, 0f, -7f, -3.14f, -7f, -7f)
            curveTo(5f, 9.07f, 6.81f, 6.55f, 9.37f, 5.51f)
            close()
            moveTo(12f, 3f)
            curveToRelative(-4.97f, 0f, -9f, 4.03f, -9f, 9f)
            reflectiveCurveToRelative(4.03f, 9f, 9f, 9f)
            reflectiveCurveToRelative(9f, -4.03f, 9f, -9f)
            curveToRelative(0f, -0.46f, -0.04f, -0.92f, -0.1f, -1.36f)
            curveToRelative(-0.98f, 1.37f, -2.58f, 2.26f, -4.4f, 2.26f)
            curveToRelative(-2.98f, 0f, -5.4f, -2.42f, -5.4f, -5.4f)
            curveToRelative(0f, -1.81f, 0.89f, -3.42f, 2.26f, -4.4f)
            curveTo(12.92f, 3.04f, 12.46f, 3f, 12f, 3f)
            lineTo(12f, 3f)
            close()
        }
    }
}

internal val LightMode: ImageVector by lazy {
    materialIcon("Outlined.LightMode") {
        materialPath {
            moveTo(12f, 9f)
            curveToRelative(1.65f, 0f, 3f, 1.35f, 3f, 3f)
            reflectiveCurveToRelative(-1.35f, 3f, -3f, 3f)
            reflectiveCurveToRelative(-3f, -1.35f, -3f, -3f)
            reflectiveCurveTo(10.35f, 9f, 12f, 9f)
            moveTo(12f, 7f)
            curveToRelative(-2.76f, 0f, -5f, 2.24f, -5f, 5f)
            reflectiveCurveToRelative(2.24f, 5f, 5f, 5f)
            reflectiveCurveToRelative(5f, -2.24f, 5f, -5f)
            reflectiveCurveTo(14.76f, 7f, 12f, 7f)
            lineTo(12f, 7f)
            close()
            moveTo(2f, 13f)
            lineToRelative(2f, 0f)
            curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
            lineToRelative(-2f, 0f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
            reflectiveCurveTo(1.45f, 13f, 2f, 13f)
            close()
            moveTo(20f, 13f)
            lineToRelative(2f, 0f)
            curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
            reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
            lineToRelative(-2f, 0f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
            reflectiveCurveTo(19.45f, 13f, 20f, 13f)
            close()
            moveTo(11f, 2f)
            verticalLineToRelative(2f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
            verticalLineTo(2f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            reflectiveCurveTo(11f, 1.45f, 11f, 2f)
            close()
            moveTo(11f, 20f)
            verticalLineToRelative(2f)
            curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
            reflectiveCurveToRelative(1f, -0.45f, 1f, -1f)
            verticalLineToRelative(-2f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f)
            curveTo(11.45f, 19f, 11f, 19.45f, 11f, 20f)
            close()
            moveTo(5.99f, 4.58f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.41f, 0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.03f, 0f, 1.41f)
            lineToRelative(1.06f, 1.06f)
            curveToRelative(0.39f, 0.39f, 1.03f, 0.39f, 1.41f, 0f)
            reflectiveCurveToRelative(0.39f, -1.03f, 0f, -1.41f)
            lineTo(5.99f, 4.58f)
            close()
            moveTo(18.36f, 16.95f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.41f, 0f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.03f, 0f, 1.41f)
            lineToRelative(1.06f, 1.06f)
            curveToRelative(0.39f, 0.39f, 1.03f, 0.39f, 1.41f, 0f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, 0f, -1.41f)
            lineTo(18.36f, 16.95f)
            close()
            moveTo(19.42f, 5.99f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, 0f, -1.41f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.41f, 0f)
            lineToRelative(-1.06f, 1.06f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.03f, 0f, 1.41f)
            reflectiveCurveToRelative(1.03f, 0.39f, 1.41f, 0f)
            lineTo(19.42f, 5.99f)
            close()
            moveTo(7.05f, 18.36f)
            curveToRelative(0.39f, -0.39f, 0.39f, -1.03f, 0f, -1.41f)
            curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.41f, 0f)
            lineToRelative(-1.06f, 1.06f)
            curveToRelative(-0.39f, 0.39f, -0.39f, 1.03f, 0f, 1.41f)
            reflectiveCurveToRelative(1.03f, 0.39f, 1.41f, 0f)
            lineTo(7.05f, 18.36f)
            close()
        }
    }
}

internal val Memory: ImageVector by lazy {
    materialIcon("Filled.Memory") {
        materialPath {
            moveTo(15f, 9f)
            lineTo(9f, 9f)
            verticalLineToRelative(6f)
            horizontalLineToRelative(6f)
            lineTo(15f, 9f)
            close()
            moveTo(13f, 13f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(2f)
            close()
            moveTo(21f, 11f)
            lineTo(21f, 9f)
            horizontalLineToRelative(-2f)
            lineTo(19f, 7f)
            curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
            horizontalLineToRelative(-2f)
            lineTo(15f, 3f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(-2f)
            lineTo(11f, 3f)
            lineTo(9f, 3f)
            verticalLineToRelative(2f)
            lineTo(7f, 5f)
            curveToRelative(-1.1f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(2f)
            lineTo(3f, 9f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(2f)
            lineTo(3f, 13f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(2f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(2f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(2f)
            close()
            moveTo(17f, 17f)
            lineTo(7f, 17f)
            lineTo(7f, 7f)
            horizontalLineToRelative(10f)
            verticalLineToRelative(10f)
            close()
        }
    }
}

internal val Notifications: ImageVector by lazy {
    materialIcon("Outlined.Notifications") {
        materialPath {
            moveTo(12f, 22f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            horizontalLineToRelative(-4f)
            curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
            close()
            moveTo(18f, 16f)
            verticalLineToRelative(-5f)
            curveToRelative(0f, -3.07f, -1.63f, -5.64f, -4.5f, -6.32f)
            lineTo(13.5f, 4f)
            curveToRelative(0f, -0.83f, -0.67f, -1.5f, -1.5f, -1.5f)
            reflectiveCurveToRelative(-1.5f, 0.67f, -1.5f, 1.5f)
            verticalLineToRelative(0.68f)
            curveTo(7.64f, 5.36f, 6f, 7.92f, 6f, 11f)
            verticalLineToRelative(5f)
            lineToRelative(-2f, 2f)
            verticalLineToRelative(1f)
            horizontalLineToRelative(16f)
            verticalLineToRelative(-1f)
            lineToRelative(-2f, -2f)
            close()
            moveTo(16f, 17f)
            lineTo(8f, 17f)
            verticalLineToRelative(-6f)
            curveToRelative(0f, -2.48f, 1.51f, -4.5f, 4f, -4.5f)
            reflectiveCurveToRelative(4f, 2.02f, 4f, 4.5f)
            verticalLineToRelative(6f)
            close()
        }
    }
}

internal val OpenInNew: ImageVector by lazy {
    materialIcon("AutoMirrored.Outlined.OpenInNew", autoMirror = true) {
        materialPath {
            moveTo(19f, 19f)
            horizontalLineTo(5f)
            verticalLineTo(5f)
            horizontalLineToRelative(7f)
            verticalLineTo(3f)
            horizontalLineTo(5f)
            curveToRelative(-1.11f, 0f, -2f, 0.9f, -2f, 2f)
            verticalLineToRelative(14f)
            curveToRelative(0f, 1.1f, 0.89f, 2f, 2f, 2f)
            horizontalLineToRelative(14f)
            curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
            verticalLineToRelative(-7f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(7f)
            close()
            moveTo(14f, 3f)
            verticalLineToRelative(2f)
            horizontalLineToRelative(3.59f)
            lineToRelative(-9.83f, 9.83f)
            lineToRelative(1.41f, 1.41f)
            lineTo(19f, 6.41f)
            verticalLineTo(10f)
            horizontalLineToRelative(2f)
            verticalLineTo(3f)
            horizontalLineToRelative(-7f)
            close()
        }
    }
}

internal val ToggleOff: ImageVector by lazy {
    materialIcon("Outlined.ToggleOff") {
        materialPath {
            moveTo(17f, 6f)
            lineTo(7f, 6f)
            curveToRelative(-3.31f, 0f, -6f, 2.69f, -6f, 6f)
            reflectiveCurveToRelative(2.69f, 6f, 6f, 6f)
            horizontalLineToRelative(10f)
            curveToRelative(3.31f, 0f, 6f, -2.69f, 6f, -6f)
            reflectiveCurveToRelative(-2.69f, -6f, -6f, -6f)
            close()
            moveTo(17f, 16f)
            lineTo(7f, 16f)
            curveToRelative(-2.21f, 0f, -4f, -1.79f, -4f, -4f)
            reflectiveCurveToRelative(1.79f, -4f, 4f, -4f)
            horizontalLineToRelative(10f)
            curveToRelative(2.21f, 0f, 4f, 1.79f, 4f, 4f)
            reflectiveCurveToRelative(-1.79f, 4f, -4f, 4f)
            close()
            moveTo(7f, 9f)
            curveToRelative(-1.66f, 0f, -3f, 1.34f, -3f, 3f)
            reflectiveCurveToRelative(1.34f, 3f, 3f, 3f)
            reflectiveCurveToRelative(3f, -1.34f, 3f, -3f)
            reflectiveCurveToRelative(-1.34f, -3f, -3f, -3f)
            close()
        }
    }
}

internal val ToggleOn: ImageVector by lazy {
    materialIcon("Outlined.ToggleOn") {
        materialPath {
            moveTo(17f, 6f)
            lineTo(7f, 6f)
            curveToRelative(-3.31f, 0f, -6f, 2.69f, -6f, 6f)
            reflectiveCurveToRelative(2.69f, 6f, 6f, 6f)
            horizontalLineToRelative(10f)
            curveToRelative(3.31f, 0f, 6f, -2.69f, 6f, -6f)
            reflectiveCurveToRelative(-2.69f, -6f, -6f, -6f)
            close()
            moveTo(17f, 16f)
            lineTo(7f, 16f)
            curveToRelative(-2.21f, 0f, -4f, -1.79f, -4f, -4f)
            reflectiveCurveToRelative(1.79f, -4f, 4f, -4f)
            horizontalLineToRelative(10f)
            curveToRelative(2.21f, 0f, 4f, 1.79f, 4f, 4f)
            reflectiveCurveToRelative(-1.79f, 4f, -4f, 4f)
            close()
            moveTo(17f, 9f)
            curveToRelative(-1.66f, 0f, -3f, 1.34f, -3f, 3f)
            reflectiveCurveToRelative(1.34f, 3f, 3f, 3f)
            reflectiveCurveToRelative(3f, -1.34f, 3f, -3f)
            reflectiveCurveToRelative(-1.34f, -3f, -3f, -3f)
            close()
        }
    }
}

internal val VerifiedUser: ImageVector by lazy {
    materialIcon("Outlined.VerifiedUser") {
        materialPath {
            moveTo(12f, 1f)
            lineTo(3f, 5f)
            verticalLineToRelative(6f)
            curveToRelative(0f, 5.55f, 3.84f, 10.74f, 9f, 12f)
            curveToRelative(5.16f, -1.26f, 9f, -6.45f, 9f, -12f)
            lineTo(21f, 5f)
            lineToRelative(-9f, -4f)
            close()
            moveTo(19f, 11f)
            curveToRelative(0f, 4.52f, -2.98f, 8.69f, -7f, 9.93f)
            curveToRelative(-4.02f, -1.24f, -7f, -5.41f, -7f, -9.93f)
            lineTo(5f, 6.3f)
            lineToRelative(7f, -3.11f)
            lineToRelative(7f, 3.11f)
            lineTo(19f, 11f)
            close()
            moveTo(7.41f, 11.59f)
            lineTo(6f, 13f)
            lineToRelative(4f, 4f)
            lineToRelative(8f, -8f)
            lineToRelative(-1.41f, -1.42f)
            lineTo(10f, 14.17f)
            close()
        }
    }
}
