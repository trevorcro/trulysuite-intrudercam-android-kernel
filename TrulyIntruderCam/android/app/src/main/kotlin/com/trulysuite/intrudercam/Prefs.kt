package com.trulysuite.intrudercam

/** The settings CaptureService reads, written by the Dart UI (setOptions). */
object Prefs {
    const val NAME = "intrudercam"
    const val ENABLED = "enabled"          // protection on (also drives boot restart)
    const val LENGTH = "lengthSec"         // clip length, default 10
    const val FRONT = "useFront"           // front camera (else back), default true
    const val KEEP = "keepN"               // keep at most this many clips, default 50
    const val ON_UNLOCK = "onUnlock"       // record when unlocked, default true
    const val ON_WRONG_PIN = "onWrongPin"  // record on a wrong PIN (needs admin), default true
}
