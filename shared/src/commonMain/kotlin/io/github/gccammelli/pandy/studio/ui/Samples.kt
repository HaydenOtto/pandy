// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.res.Res
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes

/**
 * The models Studio's first screen offers to someone with nothing to print yet: things people like to print, then
 * two plain test shapes. 3DBenchy (the 3D-printing test boat by Creative Tools, in the public domain under CC0 since
 * 2025) ships with the app as a lighter mesh of the original; the others are drawn by [Shapes].
 */
object Samples {
    val all: List<Pair<String, suspend () -> Mesh>> = listOf(
        "Benchy" to { Stl.read(Res.readBytes("files/benchy.stl")) },
        "Pandy" to { Shapes.pandy() },
        "Gear" to { Shapes.gear() },
        "Cube" to { Shapes.box(20f, 20f, 20f) },
    )
}
