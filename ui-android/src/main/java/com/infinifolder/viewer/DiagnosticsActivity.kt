package com.infinifolder.viewer

import android.os.Bundle
import org.infiniforge.bug.InfiniBug

/** Compatibility entry point for the shared debug-directory action. */
class DiagnosticsActivity : ViewerActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(savedInstanceState==null)InfiniBug.chooseDirectory(this)
        finish()
    }
}
