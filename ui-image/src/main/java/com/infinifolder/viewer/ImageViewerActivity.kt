package com.infinifolder.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import com.infinifolder.viewer.common.R
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import java.io.IOException
import com.infinifolder.preview.RipScriptDecoder
import com.infinifolder.preview.BitmapFrame
import com.infinifolder.preview.ImageTransform
import com.infinifolder.preview.ImageTransforms
import com.infinifolder.preview.ImageOrientationChange
import com.infinifolder.preview.ImageEncoding
import io.github.gretchycat.infinistream.StreamMetadata
import kotlin.math.roundToInt

class ImageViewerActivity : ViewerActivity() {

    private lateinit var zoomImageView: ZoomImageView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var editPanel: LinearLayout
    private lateinit var editQuillBtn: ImageView
    private lateinit var slideshowBtn: TextView
    private lateinit var repeatBtn: TextView
    private lateinit var imageCounterView:TextView
    private lateinit var animationButton:Button
    private lateinit var imageStatesButton:Button
    private var cyclePlayback:ImageAnimationPlayback?=null
    private var nativeAnimation:android.graphics.drawable.Drawable?=null
    private lateinit var animationProgressRow:LinearLayout
    private lateinit var animationSeek:SeekBar
    private lateinit var nativeAnimationProgress:ProgressBar
    private lateinit var animationTime:TextView
    private var draggingAnimation=false
    private var nativeDurationNanos=0L
    private var nativeStartedNanos=0L
    private var nativePausedNanos=0L
    private var nativePlaying=false
    private val animationProgressHandler=android.os.Handler(android.os.Looper.getMainLooper())
    private val animationProgressTick=object:Runnable {
        override fun run(){
            if(!viewerResumed || (cyclePlayback==null && nativeAnimation==null))return
            updateAnimationProgress()
            if(cycleEnabled&&!draggingAnimation)animationProgressHandler.postDelayed(this,100)
        }
    }
    private var cycleEnabled=true
    private var viewerResumed=false
    private var restoredCycleElapsed=0L
    private var restoredImageState:String?=null
    private var imageInteractionEnabled=true
    private var loadedAnimationUri:String?=null
    private val imageSystemInsets=android.graphics.Rect()

    private var currentUri: Uri? = null
    private var parentFolderUri: Uri? = null
    private var currentName: String = ""
    private var currentMime: String = ""
    private var ripMode=RipScriptDecoder.Mode.HIGH_RESOLUTION
    private var displayedRipMode:RipScriptDecoder.Mode?=null
    private lateinit var ripModeToggle:ToggleButton
    private fun isRipImage()=currentName.endsWith(".rip",true) || currentMime=="image/x-rip" ||
        decodedImageMetadata?.provenance?.transformations?.contains("image.decode.ripscrip")==true

    private var imageLoadGeneration = 0
    private var imageLoadThread: Thread? = null
    private var imageLoading=false
    private var metadataLoadGeneration = 0
    private var metadataLoadThread: Thread? = null
    private var originalBitmap: Bitmap? = null
    private var decodedImageMetadata: io.github.gretchycat.infinistream.StreamMetadata? = null
    private var isBarsVisible = true
    private var isEditMode = false
    private var hasUnsavedEdits = false

    // Folder navigation & presentation
    private val folderImages = mutableListOf<ImageNavigationItem>()
    private var currentImageIndex = 0
    private var isRepeatEnabled = false
    private var isSlideshowPlaying = false
    private val slideshowHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val slideshowRunnable = object : Runnable {
        override fun run() {
            if (!isSlideshowPlaying || !viewerResumed || isEditMode) return
            advanceSlideshow()
            if (isSlideshowPlaying) {
                slideshowHandler.postDelayed(this, 3000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ripMode=runCatching {RipScriptDecoder.Mode.valueOf(savedInstanceState?.getString("ripMode").orEmpty())}.getOrDefault(RipScriptDecoder.Mode.HIGH_RESOLUTION)
        cycleEnabled=savedInstanceState?.getBoolean("cycleEnabled",true)?:true

        val launchUri = intent.data
            ?: intent.getStringExtra("uri")?.let { Uri.parse(it) }
            ?: intent.getStringExtra(EXTRA_URI)?.let { Uri.parse(it) }

        val restore=savedInstanceState?.getString("launchUri")==launchUri?.toString()
        if(!restore)cycleEnabled=true
        val targetUri=if(restore)savedInstanceState?.getString("imageUri")?.let(Uri::parse)?:launchUri else launchUri
        if (targetUri == null) {
            Toast.makeText(this, "No image URI provided", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        currentUri = targetUri
        if(savedInstanceState?.getString("cycleUri")==targetUri.toString())
            restoredCycleElapsed=savedInstanceState.getLong("cycleElapsed",0)
        if(restore)restoredImageState=savedInstanceState?.getString("interactiveState")
        if(restore)imageInteractionEnabled=savedInstanceState?.getBoolean("imageInteractionEnabled",true)?:true
        currentName = intent.getStringExtra("displayName")
            ?: intent.getStringExtra(EXTRA_NAME)
            ?: currentUri?.lastPathSegment?.substringAfterLast('/')
            ?: "Image"
        if(restore)currentName=savedInstanceState?.getString("imageName")?:currentName
        currentMime = intent.getStringExtra("mimeType")
            ?: intent.getStringExtra(EXTRA_MIME)
            ?: "image/*"
        if(restore)currentMime=savedInstanceState?.getString("imageMime")?:currentMime
        val parentStr = intent.getStringExtra(EXTRA_PARENT_URI) ?: intent.getStringExtra("parentUri")
        parentFolderUri = if (parentStr != null) Uri.parse(parentStr) else MediaSourceAdapter.getParentDirectory(this, currentUri!!)
        if(restore){
            parentFolderUri=savedInstanceState?.getString("imageParent")?.let(Uri::parse)?:parentFolderUri
            isRepeatEnabled=savedInstanceState?.getBoolean("slideshowRepeat",false)?:false
            isSlideshowPlaying=savedInstanceState?.getBoolean("slideshowPlaying",false)?:false
        }

        buildLayout()
        loadImage(currentUri!!)
        loadFolderImages()
    }

    private fun buildLayout() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF101210.toInt())
        }

        zoomImageView = ZoomImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                if (!isEditMode) {
                    toggleBars()
                }
            }
            onHorizontalSwipe={direction->
                if(!isEditMode){
                    navigateAdjacent(direction)
                    if(isSlideshowPlaying){
                        slideshowHandler.removeCallbacks(slideshowRunnable)
                        slideshowHandler.postDelayed(slideshowRunnable,3000L)
                    }
                }
            }
        }
        root.addView(zoomImageView)

        // Top Toolbar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xCC181C17.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        // Back button
        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onBackPressed() }
        }
        topBar.addView(backBtn)

        // Title and dimensions
        val titleLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(4), 0, dp(4), 0)
        }
        titleView = TextView(this).apply {
            text = currentName
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        subtitleView = TextView(this).apply {
            text = "Loading…"
            textSize = 11f
            setTextColor(0xFFAAAAAA.toInt())
        }
        titleLayout.addView(titleView)
        titleLayout.addView(subtitleView)
        topBar.addView(titleLayout)

        ripModeToggle=ToggleButton(this).apply {
            setTextColor(0xffffffff.toInt());setPadding(dp(10),dp(8),dp(10),dp(8))
            textOn="Vector";textOff="EGA"
            isChecked=ripMode==RipScriptDecoder.Mode.HIGH_RESOLUTION
            contentDescription="RIPscrip high-resolution vector rendering"
            setOnCheckedChangeListener { _,checked ->
                val requested=if(checked)RipScriptDecoder.Mode.HIGH_RESOLUTION else RipScriptDecoder.Mode.EGA
                if(requested==ripMode)return@setOnCheckedChangeListener
                if(hasUnsavedEdits) {
                    isChecked=ripMode==RipScriptDecoder.Mode.HIGH_RESOLUTION
                    Toast.makeText(this@ImageViewerActivity,"Save or discard image edits before changing RIP mode",Toast.LENGTH_LONG).show()
                } else {
                    ripMode=requested
                    currentUri?.let {loadImage(it,preserveViewport=true)}
                }
            }
        }
        topBar.addView(ripModeToggle)

        // Edit button: Monochromatic line-art quill icon with transparent background
        editQuillBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_edit_quill)
            setColorFilter(0xFFFFFFFF.toInt())
            contentDescription = "Edit"
            val pad = dp(10)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { toggleEditMode() }
        }
        topBar.addView(editQuillBtn)

        // Fit / Fill button
        val fitFillBtn = TextView(this).apply {
            text = "⊡"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { zoomImageView.toggleFitFill() }
        }
        topBar.addView(fitFillBtn)

        // Rotate button
        val rotateBtn = TextView(this).apply {
            text = "↻"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener {
                zoomImageView.rotate90(clockwise = true)
                hasUnsavedEdits = isEditMode
            }
        }
        topBar.addView(rotateBtn)

        // Info (EXIF Inspector) button
        val infoBtn = TextView(this).apply {
            text = "ℹ"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { showMetadataInspector() }
        }
        topBar.addView(infoBtn)

        // Open with external app
        val openWithBtn = TextView(this).apply {
            text = "↗"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(10), dp(8), dp(12), dp(8))
            contentDescription = "Open with external app"
            setOnClickListener { openExternally() }
        }
        topBar.addView(openWithBtn)

        DebugTools.attachToolbarButton(this, topBar)
        root.addView(topBar)

        // Bottom Navigation Bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xCC181C17.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        val navigationRow=LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
        bottomBar.addView(navigationRow,LinearLayout.LayoutParams(-1,-2))

        val prevBtn = TextView(this).apply {
            text = "◀"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minWidth=dp(48);minHeight=dp(48);contentDescription="Previous image"
            setOnClickListener { navigateAdjacent(-1) }
        }
        navigationRow.addView(prevBtn)

        val counterView = TextView(this).apply {
            id = View.generateViewId()
            text = ""
            textSize = 13f
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        imageCounterView=counterView
        navigationRow.addView(counterView)

        val nextBtn = TextView(this).apply {
            text = "▶"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minWidth=dp(48);minHeight=dp(48);contentDescription="Next image"
            setOnClickListener { navigateAdjacent(1) }
        }
        navigationRow.addView(nextBtn)

        slideshowBtn = TextView(this).apply {
            text = "▶ Slideshow"
            textSize = 12f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { toggleSlideshow() }
        }
        navigationRow.addView(slideshowBtn)

        repeatBtn = TextView(this).apply {
            text = "🔁"
            textSize = 15f
            setTextColor(if(isRepeatEnabled)0xFF4CAF50.toInt()else 0x88FFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                isRepeatEnabled = !isRepeatEnabled
                repeatBtn.setTextColor(if (isRepeatEnabled) 0xFF4CAF50.toInt() else 0x88FFFFFF.toInt())
            }
        }
        navigationRow.addView(repeatBtn)
        animationButton=Button(this).apply {
            text="⏸ Pause animation"
            textSize=14f;isAllCaps=false;visibility=View.GONE
            contentDescription="Play or pause image animation"
            setOnClickListener{
                cycleEnabled=!cycleEnabled
                updateAnimationPlayback()
            }
        }
        val animationControls=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
        imageStatesButton=Button(this).apply{
            text="States…";isAllCaps=false;textSize=14f;visibility=View.GONE
            contentDescription="Choose interactive image state"
            setOnClickListener{
                val player=cyclePlayback?:return@setOnClickListener
                val names=player.stateNames
                if(names.isEmpty())return@setOnClickListener
                val dialog=AlertDialog.Builder(this@ImageViewerActivity).setTitle("Image state")
                    .setSingleChoiceItems(names.toTypedArray(),names.indexOf(player.currentStateName)){popup,index->
                        player.selectState(names[index]);popup.dismiss()
                    }.setNeutralButton(if(imageInteractionEnabled)"Disable touch input"else "Enable touch input"){_,_->
                        imageInteractionEnabled=!imageInteractionEnabled;updateImageInteraction()
                    }.setNegativeButton("Close",null).create()
                dialog.show()
            }
        }
        animationControls.addView(animationButton,LinearLayout.LayoutParams(0,dp(48),1f))
        animationControls.addView(imageStatesButton,LinearLayout.LayoutParams(0,dp(48),1f))
        bottomBar.addView(animationControls,LinearLayout.LayoutParams(-1,-2))
        animationProgressRow=LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE
        }
        animationSeek=SeekBar(this).apply {
            max=1000;contentDescription="Animation position"
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar:SeekBar){draggingAnimation=true;cyclePlayback?.pause()}
                override fun onProgressChanged(bar:SeekBar,progress:Int,fromUser:Boolean){
                    if(fromUser)cyclePlayback?.let{player->
                        player.seekTo((player.durationNanos.toDouble()*progress/1000).toLong().coerceAtMost(player.durationNanos-1))
                        updateAnimationProgress()
                    }
                }
                override fun onStopTrackingTouch(bar:SeekBar){draggingAnimation=false;updateAnimationPlayback()}
            })
        }
        nativeAnimationProgress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            max=1000;isIndeterminate=false;contentDescription="Native animation progress"
        }
        animationTime=TextView(this).apply {
            textSize=11f;setTextColor(0xffcccccc.toInt());typeface=android.graphics.Typeface.MONOSPACE
            setPadding(dp(6),0,0,0)
        }
        animationProgressRow.addView(animationSeek,LinearLayout.LayoutParams(0,dp(40),1f))
        animationProgressRow.addView(nativeAnimationProgress,LinearLayout.LayoutParams(0,dp(40),1f))
        animationProgressRow.addView(animationTime,LinearLayout.LayoutParams(-2,-2))
        bottomBar.addView(animationProgressRow,LinearLayout.LayoutParams(-1,-2))

        root.addView(bottomBar)

        // Edit Panel (Phase 1B)
        editPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEE1E241E.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(14))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        buildEditPanel()
        root.addView(editPanel)

        val basePad = dp(8)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val safe = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            } else null
            val left = safe?.left ?: insets.systemWindowInsetLeft
            val top = safe?.top ?: insets.systemWindowInsetTop
            val right = safe?.right ?: insets.systemWindowInsetRight
            val bottom = safe?.bottom ?: insets.systemWindowInsetBottom
            imageSystemInsets.set(left,top,right,bottom)
            topBar.setPadding(basePad + left, basePad + top, basePad + right, basePad)
            bottomBar.setPadding(basePad + left, basePad, basePad + right, basePad + bottom)
            editPanel.setPadding(basePad + left, basePad, basePad + right, basePad + bottom)
            updateImageViewport()
            insets
        }

        val viewportListener=View.OnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> updateImageViewport() }
        listOf<View>(zoomImageView,topBar,bottomBar,editPanel).forEach {it.addOnLayoutChangeListener(viewportListener)}

        setContentView(root)
    }

    private fun buildEditPanel() {
        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }

        fun toolBtn(label: String, action: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { action() }
        }

        toolsRow.addView(toolBtn("Crop") { showCropOptions() })
        toolsRow.addView(toolBtn("Rotate/Flip") { showRotateFlipOptions() })
        toolsRow.addView(toolBtn("Adjust") { showAdjustmentSliders() })
        toolsRow.addView(toolBtn("Resize") { showResizeDialog() })
        editPanel.addView(toolsRow)

        // Actions: Save, Save As, Cancel
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }

        val cancelBtn = TextView(this).apply {
            text = "Discard"
            textSize = 14f
            setTextColor(0xFFE57373.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { discardEdits() }
        }
        val saveAsBtn = TextView(this).apply {
            text = "Save As…"
            textSize = 14f
            setTextColor(0xFF81C784.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { promptSaveAs() }
        }
        val saveBtn = TextView(this).apply {
            text = "Save"
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFF4CAF50.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { commitSave(overwrite = true) }
        }

        actionRow.addView(cancelBtn)
        actionRow.addView(saveAsBtn)
        actionRow.addView(saveBtn)
        editPanel.addView(actionRow)
    }

    private fun updateImageViewport() {
        if(zoomImageView.width<=0 || zoomImageView.height<=0)return
        val top=if(topBar.visibility==View.VISIBLE && topBar.height>0)topBar.bottom-zoomImageView.top else 0
        fun bottomInset(menu:View)=if(menu.visibility==View.VISIBLE && menu.height>0)zoomImageView.bottom-menu.top else 0
        zoomImageView.setViewportInsets(imageSystemInsets.left,maxOf(imageSystemInsets.top,top),
            imageSystemInsets.right,maxOf(imageSystemInsets.bottom,bottomInset(bottomBar),bottomInset(editPanel)))
    }

    private fun toggleEditMode() {
        isEditMode = !isEditMode
        if (isEditMode) {
            stopSlideshow()
            zoomImageView.onImagePointer=null;imageStatesButton.visibility=View.GONE
            // Editing freezes the current image and cannot race animation updates.
            cyclePlayback?.close();cyclePlayback=null;animationButton.visibility=View.GONE
            animationProgressHandler.removeCallbacks(animationProgressTick);animationProgressRow.visibility=View.GONE
            freezeNativeAnimation()
            editQuillBtn.setColorFilter(0xFF81C784.toInt())
            bottomBar.visibility = View.GONE
            editPanel.visibility = View.VISIBLE
            zoomImageView.isCropMode = false
            updateImageViewport()
        } else {
            if (hasUnsavedEdits) {
                AlertDialog.Builder(this)
                    .setTitle("Discard edits?")
                    .setMessage("You have unsaved edits. Discard them?")
                    .setPositiveButton("Discard") { _, _ ->
                        discardEdits()
                    }
                    .setNegativeButton("Keep editing", null)
                    .show()
                return
            }
            discardEdits()
        }
    }

    private fun discardEdits() {
        isEditMode = false
        hasUnsavedEdits = false
        editQuillBtn.setColorFilter(0xFFFFFFFF.toInt())
        zoomImageView.isCropMode = false
        zoomImageView.brightnessOffset = 0f
        zoomImageView.contrastRatio = 1f
        zoomImageView.saturationRatio = 1f
        zoomImageView.isGrayscale = false
        editPanel.visibility = View.GONE
        bottomBar.visibility = View.VISIBLE
        updateImageViewport()
        zoomImageView.setImageBitmap(originalBitmap)
        zoomImageView.resetZoom()
    }

    private fun startCrop(aspectW: Float = 0f, aspectH: Float = 0f) {
        updateImageViewport()
        zoomImageView.setCropViewportInsets(
            if (topBar.visibility == View.VISIBLE) topBar.bottom - zoomImageView.top else 0,
            if (editPanel.visibility == View.VISIBLE) zoomImageView.bottom - editPanel.top else 0)
        zoomImageView.isCropMode = true
        if (aspectW > 0f && aspectH > 0f) zoomImageView.setCropAspectRatio(aspectW, aspectH)
    }

    private fun showCropOptions() {
        val items = arrayOf("Freeform", "Square (1:1)", "4:3", "16:9", "Apply Crop", "Cancel Crop")
        AlertDialog.Builder(this)
            .setTitle("Crop")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startCrop()
                    1 -> startCrop(1f, 1f)
                    2 -> startCrop(4f, 3f)
                    3 -> startCrop(16f, 9f)
                    4 -> {
                        if (originalBitmap == null) return@setItems
                        val cropped = zoomImageView.getCropBounds()?.let { transformBitmap(ImageTransform.Crop(it)) }
                        if (cropped != null) {
                            zoomImageView.setImageBitmap(cropped)
                            hasUnsavedEdits = true
                        }
                        zoomImageView.isCropMode = false
                        zoomImageView.resetZoom()
                    }
                    5 -> { zoomImageView.isCropMode = false }
                }
            }.show()
    }

    private fun showRotateFlipOptions() {
        val items = arrayOf("Rotate 90° CW", "Rotate 90° CCW", "Flip Horizontal", "Flip Vertical")
        AlertDialog.Builder(this)
            .setTitle("Rotate & Flip")
            .setItems(items) { _, which ->
                val change = when (which) {
                    0 -> ImageOrientationChange.ROTATE_CLOCKWISE
                    1 -> ImageOrientationChange.ROTATE_COUNTERCLOCKWISE
                    2 -> ImageOrientationChange.FLIP_HORIZONTAL
                    else -> ImageOrientationChange.FLIP_VERTICAL
                }
                val transformed = transformBitmap(ImageTransform.Orient(change)) ?: return@setItems
                zoomImageView.setImageBitmap(transformed)
                zoomImageView.resetZoom()
                hasUnsavedEdits = true
            }.show()
    }

    private fun showAdjustmentSliders() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }

        fun sliderRow(name: String, min: Int, max: Int, initial: Int, onProgress: (Int) -> Unit) {
            val label = TextView(this).apply { text = "$name: $initial"; textSize = 13f }
            val sb = SeekBar(this).apply {
                this.max = max - min
                progress = initial - min
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                        val actual = value + min
                        label.text = "$name: $actual"
                        onProgress(actual)
                        hasUnsavedEdits = true
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            layout.addView(label)
            layout.addView(sb)
        }

        sliderRow("Brightness", -80, 80, zoomImageView.brightnessOffset.toInt()) {
            zoomImageView.brightnessOffset = it.toFloat()
        }
        sliderRow("Contrast (%)", 50, 250, (zoomImageView.contrastRatio * 100).toInt()) {
            zoomImageView.contrastRatio = it / 100f
        }
        sliderRow("Saturation (%)", 0, 200, (zoomImageView.saturationRatio * 100).toInt()) {
            zoomImageView.saturationRatio = it / 100f
        }

        val grayCheck = CheckBox(this).apply {
            text = "Grayscale"
            isChecked = zoomImageView.isGrayscale
            setOnCheckedChangeListener { _, checked ->
                zoomImageView.isGrayscale = checked
                hasUnsavedEdits = true
            }
        }
        layout.addView(grayCheck)

        AlertDialog.Builder(this)
            .setTitle("Adjust Colors")
            .setView(layout)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showResizeDialog() {
        val bmp = originalBitmap ?: return
        val resizeMetadata = decodedImageMetadata
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }

        val wInput = EditText(this).apply {
            hint = "Width px"
            setText(bmp.width.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val hInput = EditText(this).apply {
            hint = "Height px"
            setText(bmp.height.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val aspectCheck = CheckBox(this).apply {
            text = "Maintain Aspect Ratio"
            isChecked = true
        }

        val origAspect = bmp.width.toFloat() / bmp.height.toFloat()
        wInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                if (aspectCheck.isChecked && wInput.hasFocus()) {
                    val w = s.toString().toIntOrNull() ?: return
                    hInput.setText((w / origAspect).roundToInt().toString())
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        layout.addView(TextView(this).apply { text = "Current: ${bmp.width} × ${bmp.height} px" })
        layout.addView(wInput)
        layout.addView(hInput)
        layout.addView(aspectCheck)

        AlertDialog.Builder(this)
            .setTitle("Resize Image")
            .setView(layout)
            .setPositiveButton("Resize") { _, _ ->
                val newW = wInput.text.toString().toIntOrNull()?.coerceIn(1, 10000) ?: return@setPositiveButton
                val newH = hInput.text.toString().toIntOrNull()?.coerceIn(1, 10000) ?: return@setPositiveButton
                val scaled = transformBitmap(ImageTransform.Resize(newW, newH), bmp, resizeMetadata) ?: return@setPositiveButton
                zoomImageView.setImageBitmap(scaled)
                zoomImageView.resetZoom()
                hasUnsavedEdits = true
                subtitleView.text = "$newW × $newH px"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun commitSave(overwrite: Boolean) {
        // This editor currently operates on a sampled, single-frame bitmap.
        // Preserve original resolution, animation, vector data, and metadata by exporting a copy.
        if (overwrite) Toast.makeText(this, "Save a PNG copy to preserve the original image", Toast.LENGTH_LONG).show()
        promptSaveAs()
    }

    private fun promptSaveAs() {
        val intent = io.github.gretchycat.infiniselect.StorageAccess.createDocumentIntent(this,
            "image-viewer", "Save image copy", currentName.substringBeforeLast('.') + "_edited.png", "image/png")
        startActivityForResult(intent, 901)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 901 && resultCode == RESULT_OK) data?.data?.let(::performSave)
    }

    private fun currentFrame(bitmap: Bitmap, metadata: StreamMetadata? = decodedImageMetadata): BitmapFrame = BitmapFrame(bitmap,
        provenance = metadata?.provenance ?: io.github.gretchycat.infinistream.Provenance(),
        warnings = metadata?.warnings ?: emptyList())

    private fun transformBitmap(transform: ImageTransform, bitmap: Bitmap? = originalBitmap,
        metadata: StreamMetadata? = decodedImageMetadata): Bitmap? {
        val source = bitmap ?: return null
        return currentFrame(source, metadata).use { input ->
            ImageTransforms.apply(input, transform).use { output ->
                decodedImageMetadata = output.metadata
                output.takeBitmap().also { originalBitmap = it }
            }
        }
    }

    private fun performSave(targetUri: Uri) {
        val bmp = originalBitmap ?: return
        if (targetUri.toString() == currentUri?.toString()) {
            Toast.makeText(this, "Choose a new file to preserve the original image", Toast.LENGTH_LONG).show()
            return
        }
        val data = try {
            currentFrame(bmp).use { input -> ImageEncoding.png(input).use { it.takeBytes() } }
        } catch (_: IOException) {
            Toast.makeText(this, "Could not encode image; original retained", Toast.LENGTH_LONG).show()
            return
        }

        Thread {
            val res = MediaSourceAdapter.saveContent(this, targetUri, data)
            runOnUiThread {
                if (res is ProviderResult.Success) {
                    Toast.makeText(this, "Saved successfully (${data.size / 1024} KB)", Toast.LENGTH_SHORT).show()
                    hasUnsavedEdits = false
                    toggleEditMode()
                } else if (res is ProviderResult.Failure) {
                    Toast.makeText(this, "Failed to save: ${res.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    override fun onSaveInstanceState(outState:Bundle) {
        val launchUri=intent.data?:intent.getStringExtra("uri")?.let(Uri::parse)?:intent.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        outState.putString("launchUri",launchUri?.toString())
        outState.putString("imageUri",currentUri?.toString());outState.putString("imageName",currentName)
        outState.putString("imageMime",currentMime);outState.putString("imageParent",parentFolderUri?.toString())
        outState.putString("interactiveState",cyclePlayback?.currentStateName)
        outState.putBoolean("imageInteractionEnabled",imageInteractionEnabled)
        outState.putBoolean("slideshowPlaying",isSlideshowPlaying);outState.putBoolean("slideshowRepeat",isRepeatEnabled)
        outState.putString("ripMode",ripMode.name)
        outState.putBoolean("cycleEnabled",cycleEnabled)
        outState.putString("cycleUri",currentUri?.toString())
        outState.putLong("cycleElapsed",cyclePlayback?.elapsedNanos?:restoredCycleElapsed)
        super.onSaveInstanceState(outState)
    }

    private fun loadImage(uri: Uri,preserveViewport:Boolean=false) {
        imageLoading=true
        zoomImageView.onImagePointer=null;imageStatesButton.visibility=View.GONE
        if(loadedAnimationUri!=null && loadedAnimationUri!=uri.toString()){
            cycleEnabled=true;restoredCycleElapsed=0;restoredImageState=null
        }
        loadedAnimationUri=uri.toString()
        (nativeAnimation as? android.graphics.drawable.Animatable)?.stop();nativeAnimation=null
        nativePlaying=false;nativeDurationNanos=0;nativePausedNanos=0;draggingAnimation=false
        animationProgressHandler.removeCallbacks(animationProgressTick);animationProgressRow.visibility=View.GONE
        cyclePlayback?.close();cyclePlayback=null;animationButton.visibility=View.GONE
        ripModeToggle.visibility=if(isRipImage())View.VISIBLE else View.GONE
        ripModeToggle.isChecked=ripMode==RipScriptDecoder.Mode.HIGH_RESOLUTION
        val renderingMode=ripMode
        subtitleView.text = "Loading…"
        metadataLoadGeneration++
        metadataLoadThread?.interrupt()
        val generation = ++imageLoadGeneration
        val decodeName = currentName
        val decodeMime = currentMime
        imageLoadThread?.interrupt()
        imageLoadThread = Thread {
            var decodeFailure:String?=null
            val frame = try {
                // Decode at high screen resolution (up to 2560px max side) without unbounded RAM exhaustion
                com.infinifolder.preview.CanvasStreams.decodeViewer(contentResolver,
                    MediaSourceAdapter.resource(this, uri), uri, 2560,renderingMode)
            } catch (t: Throwable) {
                if(t !is java.io.InterruptedIOException){
                    decodeFailure=t.message
                    com.infinifolder.storage.DiagnosticLog.record("viewer.image.decode-failed",error=t)
                }
                null
            }
            if (decodeName.endsWith(".ora", true) || decodeMime in setOf("image/openraster", "application/openraster")) {
                com.infinifolder.storage.DiagnosticLog.record("viewer.image.ora.decode",
                    "name=$decodeName mime=$decodeMime decoded=${frame != null} " +
                        "size=${frame?.bitmap?.width ?: 0}x${frame?.bitmap?.height ?: 0} " +
                        "route=${frame?.metadata?.provenance?.transformations?.joinToString(",") ?: "none"} " +
                        "animation=${frame?.animation?.description ?: "none"} " +
                        "diagnostic=${frame?.decodeDiagnostics ?: "no decoder trace"}")
            }
            val bmp = frame?.bitmap

            runOnUiThread {
                if (isFinishing || isDestroyed || generation != imageLoadGeneration) {
                    bmp?.recycle()
                    return@runOnUiThread
                }
                imageLoading=false
                if (bmp != null) {
                    decodedImageMetadata = frame?.metadata
                    originalBitmap = bmp
                    if(preserveViewport)zoomImageView.setImageBitmapPreservingViewport(bmp)
                    else zoomImageView.setImageBitmap(bmp)
                    val rip=isRipImage()
                    displayedRipMode=if(rip)renderingMode else null
                    ripModeToggle.visibility=if(rip)View.VISIBLE else View.GONE
                    (zoomImageView.drawable as? android.graphics.drawable.BitmapDrawable)?.paint?.isFilterBitmap= !rip || renderingMode!=RipScriptDecoder.Mode.EGA
                    val renderWarnings=frame?.metadata?.warnings.orEmpty()
                    val animation=frame?.animation?:frame?.colorCycling
                    val animatedDrawable=frame?.animationDrawable
                    subtitleView.text = "${bmp.width} × ${bmp.height} px" +
                        (if(animation!=null)" · ${animation.description}"else if(animatedDrawable!=null)" · Animated image"else "") +
                        (if(renderWarnings.isEmpty())"" else " · Format notice")
                    if(animation!=null&&!isEditMode){
                        cyclePlayback=ImageAnimationPlayback(animation,bmp,restoredCycleElapsed,
                            changed={zoomImageView.invalidate()},failed={error->
                                cycleEnabled=false;animationButton.text="Animation unavailable";animationButton.isEnabled=false
                                com.infinifolder.storage.DiagnosticLog.record("viewer.image.animation-failed",error=error)
                                Toast.makeText(this,"Animation stopped: ${error.message}",Toast.LENGTH_LONG).show()
                            })
                        if(animation is com.infinifolder.preview.InteractiveBitmapAnimation){
                            imageStatesButton.visibility=View.VISIBLE
                            updateImageInteraction()
                            zoomImageView.contentDescription="Interactive image. Touch and drag, or choose a state. Use the arrows for other images."
                            restoredImageState?.let{cyclePlayback?.selectState(it)};restoredImageState=null
                        }else zoomImageView.contentDescription=currentName
                        restoredCycleElapsed=0
                        animationButton.isEnabled=true
                        animationButton.visibility=if(animation.needsContinuousFrames)View.VISIBLE else View.GONE
                        configureAnimationProgress(animation.durationNanos,true)
                        updateAnimationPlayback()
                    }
                    if(animatedDrawable!=null && !isEditMode){
                        nativeAnimation=animatedDrawable
                        nativeDurationNanos=frame.animationDurationNanos
                        zoomImageView.setImageDrawable(animatedDrawable);zoomImageView.resetZoom()
                        animationButton.isEnabled=true;animationButton.visibility=View.VISIBLE
                        configureAnimationProgress(nativeDurationNanos,false)
                        updateAnimationPlayback()
                    }
                    if(renderWarnings.isNotEmpty()) {
                        com.infinifolder.storage.DiagnosticLog.record("viewer.image.render-warning",
                            "name=$currentName warnings=${renderWarnings.joinToString("; ")}")
                        Toast.makeText(this,renderWarnings.take(3).joinToString("\n"),Toast.LENGTH_LONG).show()
                    }
                    if (!isEditMode && ViewerLaunch.requestsEdit(intent)) toggleEditMode()
                } else {
                    if (openAsTextIfSupported(uri)) return@runOnUiThread
                    if(preserveViewport)displayedRipMode?.let {
                        ripMode=it
                        ripModeToggle.isChecked=it==RipScriptDecoder.Mode.HIGH_RESOLUTION
                    }
                    subtitleView.text = "Failed to decode image"
                    Toast.makeText(this, decodeFailure?:"Cannot decode this image format.", Toast.LENGTH_LONG).show()
                }
            }
        }.apply { start() }
    }

    /** Some image-family documents (notably PostScript without a raster preview) are readable source. */
    private fun openAsTextIfSupported(uri: Uri): Boolean {
        val sourceMetadata = StreamMetadata(
            name = currentName,
            content = io.github.gretchycat.infinistream.ContentType(mimeType = currentMime),
            capabilities = setOf(io.github.gretchycat.infinistream.Capability.READ,
                io.github.gretchycat.infinistream.Capability.REOPEN),
            provenance = io.github.gretchycat.infinistream.Provenance(source = uri.toString())
        )
        val source = object : io.github.gretchycat.infinistream.SourceResource {
            override val metadata = sourceMetadata
            override fun open() = MediaSourceAdapter.openDocumentSource(this@ImageViewerActivity, uri)
        }
        val resource = io.github.gretchycat.infinistream.CapabilityResource(
            sourceMetadata, uri.toString(), source = source
        )
        val textViewer = runCatching {
            ViewerComponents.resolve(resource, mediaType = MediaType.TEXT)
        }.getOrNull() ?: return false
        return runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setClassName(this@ImageViewerActivity, textViewer.activityClassName)
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("uri", uri.toString())
                putExtra("extra_uri", uri.toString())
                putExtra("displayName", currentName)
                putExtra("extra_name", currentName)
                putExtra("mimeType", "text/plain")
                putExtra("extra_mime", "text/plain")
                parentFolderUri?.let { putExtra("parentUri", it.toString()) }
                clipData = android.content.ClipData.newRawUri(currentName, uri)
            })
            finish()
            true
        }.getOrDefault(false)
    }

    private fun updateAnimationPlayback(){
        val play=cycleEnabled&&viewerResumed&&!isEditMode
        if(::animationButton.isInitialized){
            animationButton.text=if(cycleEnabled)"⏸ Pause animation"else "▶ Play animation"
            animationButton.contentDescription=if(cycleEnabled)"Pause image animation"else "Play image animation"
        }
        if(play&&!draggingAnimation)cyclePlayback?.play()else cyclePlayback?.pause(cancelPending=!viewerResumed || isEditMode)
        (nativeAnimation as? android.graphics.drawable.Animatable)?.let{
            if(play && !nativePlaying){
                nativeStartedNanos=android.os.SystemClock.elapsedRealtimeNanos();nativePausedNanos=0;nativePlaying=true;it.start()
            }else if(!play && nativePlaying){
                nativePausedNanos=android.os.SystemClock.elapsedRealtimeNanos()-nativeStartedNanos;nativePlaying=false;it.stop()
            }
        }
        animationProgressHandler.removeCallbacks(animationProgressTick)
        if(viewerResumed && (cyclePlayback!=null || nativeAnimation!=null))animationProgressHandler.post(animationProgressTick)
    }

    private fun updateImageInteraction(){
        zoomImageView.onImagePointer=if(imageInteractionEnabled && !isEditMode && cyclePlayback?.stateNames?.isNotEmpty()==true){
            {kind,x,y->cyclePlayback?.pointerEvent(kind,x,y);Unit}
        }else null
    }

    private fun configureAnimationProgress(duration:Long,seekable:Boolean){
        animationProgressRow.visibility=if(duration>0)View.VISIBLE else View.GONE
        animationSeek.visibility=if(seekable)View.VISIBLE else View.GONE
        nativeAnimationProgress.visibility=if(seekable)View.GONE else View.VISIBLE
        updateAnimationProgress()
    }

    private fun updateAnimationProgress(){
        val duration=cyclePlayback?.durationNanos?:nativeDurationNanos
        if(duration<=0)return
        val elapsed=cyclePlayback?.elapsedNanos?:if(nativePlaying)
            android.os.SystemClock.elapsedRealtimeNanos()-nativeStartedNanos else nativePausedNanos
        val position=elapsed.coerceAtLeast(0)%duration
        val progress=(position.toDouble()*1000/duration).toInt()
        if(!draggingAnimation)animationSeek.progress=progress
        nativeAnimationProgress.progress=progress
        fun time(nanos:Long):String {
            val tenths=nanos/100_000_000
            return "%d:%02d.%d".format(java.util.Locale.ROOT,tenths/600,tenths/10%60,tenths%10)
        }
        animationTime.text="${time(position)} / ${time(duration)}"
    }

    private fun freezeNativeAnimation(){
        val drawable=nativeAnimation?:return
        (drawable as? android.graphics.drawable.Animatable)?.stop()
        originalBitmap?.takeIf{!it.isRecycled && it.isMutable}?.let{bitmap->
            val oldBounds=android.graphics.Rect(drawable.bounds)
            drawable.setBounds(0,0,bitmap.width,bitmap.height)
            bitmap.eraseColor(0);drawable.draw(android.graphics.Canvas(bitmap));drawable.bounds=oldBounds
            zoomImageView.setImageBitmapPreservingViewport(bitmap)
        }
        nativeAnimation=null
        nativePlaying=false
    }

    private fun showMetadataInspector() {
        val uri = currentUri ?: return
        val bmp = originalBitmap
        val infoList = mutableListOf<String>()

        infoList += "Name: $currentName"
        infoList += "MIME: $currentMime"
        decodedImageMetadata?.warnings?.takeIf{it.isNotEmpty()}?.let{warnings->
            infoList += "Format notices:"
            infoList += warnings
        }
        if (bmp != null) {
            infoList += "Dimensions: ${bmp.width} × ${bmp.height} px"
            val mp = (bmp.width.toDouble() * bmp.height.toDouble() / 1_000_000.0)
            infoList += "Resolution: %.1f Megapixels".format(mp)
            infoList += "Config: ${bmp.config}"
            com.infinifolder.preview.BitmapFrame(bmp, provenance = decodedImageMetadata?.provenance ?: io.github.gretchycat.infinistream.Provenance()).metadata.attributes["colorSpace"]?.let { infoList += "Color space: $it" }
        }

        val generation = ++metadataLoadGeneration
        metadataLoadThread?.interrupt()
        metadataLoadThread = Thread {
            val fields = try {
                MediaSourceAdapter.openSource(applicationContext, uri).use { source ->
                    com.infinifolder.preview.ImageMetadata.read(source).use { it.fields }
                }
            } catch (_: Exception) {
                null // Preserve the inspector's basic details when EXIF is absent/unreadable.
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != metadataLoadGeneration) return@runOnUiThread
                fields?.let { infoList += it.inspectorLines() }
                displayMetadataDialog(infoList)
            }
        }.apply { start() }
    }

    private fun displayMetadataDialog(infoList: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("Image Details")
            .setItems(infoList.toTypedArray(), null)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun loadFolderImages() {
        val parent = parentFolderUri
        val initial = ImageNavigationItem(currentUri.toString(), currentName, currentMime)
        Thread {
            val snapshot = ImageNavigationOrder.read(this, intent)?.takeIf { list -> list.any { it.uri == initial.uri } }
            val images = snapshot ?: runCatching {
                parent?.let { MediaSourceAdapter.listFolder(this, it) }.orEmpty()
                    .filter { MediaTypeDetector.detect(it.metadata.name, it.metadata.mimeType) == MediaType.IMAGE }
                    .sortedWith(compareBy<ResourceEntry> { it.metadata.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.metadata.name })
                    .map { ImageNavigationItem(it.uri.toString(), it.metadata.name, it.metadata.mimeType) }
            }.getOrDefault(emptyList())
            val list = if (images.any { it.uri == initial.uri }) images else listOf(initial) + images
            runOnUiThread {
                if(isFinishing||isDestroyed)return@runOnUiThread
                folderImages.clear()
                folderImages.addAll(list)
                currentImageIndex = folderImages.indexOfFirst { it.uri == currentUri?.toString() }.coerceAtLeast(0)
                updateCounter()
            }
        }.start()
    }

    private fun updateCounter() {
        val counterView=imageCounterView
        if (folderImages.isNotEmpty()) {
            counterView.text = "${currentImageIndex + 1} / ${folderImages.size}"
        } else {
            counterView.text = ""
        }
    }

    private fun toggleSlideshow() {
        isSlideshowPlaying = !isSlideshowPlaying
        if (isSlideshowPlaying) {
            slideshowBtn.text = "⏸ Pause"
            slideshowBtn.setTextColor(0xFF4CAF50.toInt())
            slideshowHandler.postDelayed(slideshowRunnable, 3000L)
        } else {
            stopSlideshow()
        }
    }

    private fun stopSlideshow() {
        isSlideshowPlaying = false
        if(::slideshowBtn.isInitialized){
            slideshowBtn.text = "▶ Slideshow"
            slideshowBtn.setTextColor(0xFFFFFFFF.toInt())
        }
        slideshowHandler.removeCallbacks(slideshowRunnable)
    }

    private fun advanceSlideshow() {
        if (folderImages.isEmpty() || imageLoading || isEditMode || zoomImageView.isUserInteracting || draggingAnimation || !hasWindowFocus()) return
        if (currentImageIndex < folderImages.size - 1) {
            navigateAdjacent(1,automatic=true)
        } else {
            if (isRepeatEnabled) {
                navigateAdjacent(1,automatic=true)
            } else {
                // Repeat not enabled and finished playing through: auto close!
                stopSlideshow()
                finish()
            }
        }
    }

    private fun navigateAdjacent(delta: Int,automatic:Boolean=false) {
        if (folderImages.isEmpty()) return
        if (hasUnsavedEdits) {
            Toast.makeText(this, "Please save or discard edits first", Toast.LENGTH_SHORT).show()
            return
        }
        val nextIdx = if(isRepeatEnabled)Math.floorMod(currentImageIndex+delta,folderImages.size)else currentImageIndex+delta
        if (nextIdx in folderImages.indices) {
            currentImageIndex = nextIdx
            val nextEntry = folderImages[nextIdx]
            currentUri = Uri.parse(nextEntry.uri)
            currentName = nextEntry.name
            currentMime = nextEntry.mime
            titleView.text = currentName
            updateCounter()
            loadImage(Uri.parse(nextEntry.uri))
        } else if (delta > 0 && automatic && isSlideshowPlaying) {
            stopSlideshow()
            finish()
        }
    }

    override fun onResume(){
        super.onResume();viewerResumed=true
        updateAnimationPlayback()
        if(isSlideshowPlaying && ::slideshowBtn.isInitialized){
            slideshowBtn.text="⏸ Pause";slideshowBtn.setTextColor(0xFF4CAF50.toInt())
            slideshowHandler.removeCallbacks(slideshowRunnable);slideshowHandler.postDelayed(slideshowRunnable,3000L)
        }
    }
    override fun onPause(){
        if(::zoomImageView.isInitialized)zoomImageView.cancelUserInteraction()
        slideshowHandler.removeCallbacks(slideshowRunnable)
        viewerResumed=false;updateAnimationPlayback();super.onPause()
    }
    override fun onDestroy() {
        animationProgressHandler.removeCallbacksAndMessages(null)
        cyclePlayback?.close();cyclePlayback=null
        (nativeAnimation as? android.graphics.drawable.Animatable)?.stop();nativeAnimation=null
        imageLoadGeneration++
        imageLoadThread?.interrupt()
        imageLoadThread = null
        metadataLoadGeneration++
        metadataLoadThread?.interrupt()
        metadataLoadThread = null
        stopSlideshow()
        super.onDestroy()
    }

    private fun openExternally() {
        val uri = currentUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, currentMime.ifEmpty { "image/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Open image with…"))
        } catch (_: Exception) {
            Toast.makeText(this, "No external application found for this image.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleBars() {
        isBarsVisible = !isBarsVisible
        val vis = if (isBarsVisible) View.VISIBLE else View.GONE
        topBar.visibility = vis
        bottomBar.visibility = vis
        updateImageViewport()
    }

    override fun onBackPressed() {
        com.infinifolder.storage.DiagnosticLog.record("viewer.image.back", "editing=$isEditMode unsaved=$hasUnsavedEdits finishing=$isFinishing")
        stopSlideshow()
        if (isEditMode && hasUnsavedEdits) {
            AlertDialog.Builder(this)
                .setTitle("Discard edits?")
                .setMessage("You have unsaved edits. Discard them?")
                .setPositiveButton("Discard") { _, _ -> returnToFileManager() }
                .setNegativeButton("Keep editing", null)
                .show()
            return
        }
        returnToFileManager()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_MIME = "extra_mime"
        const val EXTRA_PARENT_URI = "extra_parent_uri"
    }
}
