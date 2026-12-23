package com.pixia.litertserver

import java.io.File

fun isModelFileName(name: String) = name.endsWith(".tflite") || name.endsWith(".litertlm")

/** Resolves a name sent by a client; null if it could leave [modelsDir] or inject HTML in the admin page. */
fun modelFile(modelsDir: File, name: String?): File? =
    if (name != null && isModelFileName(name) && name.none { it in "/\\'\"<>" || it.isISOControl() }) {
        File(modelsDir, name)
    } else null
