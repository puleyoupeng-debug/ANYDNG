package com.anycam.mobile

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.os.Handler
import android.os.Looper
import android.view.ViewConfiguration
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anycam.mobile.ui.SheetLookAdapter
import com.anycam.mobile.capture.CaptureSaver
import com.anycam.mobile.capture.ExportFormat
import com.anycam.mobile.capture.ExportOptions
import com.anycam.mobile.bokeh.BokehEngine
import com.anycam.mobile.bokeh.BokehLook
import com.anycam.mobile.bokeh.BokehOptions
import com.anycam.mobile.bokeh.DepthMap
import com.anycam.mobile.oppo.OppoEngine
import com.anycam.mobile.oppo.OppoParams
import com.anycam.mobile.x2d.X2dEngine
import com.anycam.mobile.color.Adjustments
import com.anycam.mobile.color.ColorEngine
import com.anycam.mobile.color.DcpProfiles
import com.anycam.mobile.color.LookPreset
import com.anycam.mobile.color.Looks
import com.anycam.mobile.color.RenderPool
import com.anycam.mobile.color.SourceCalibrator
import com.anycam.mobile.databinding.ActivityMainBinding
import com.anycam.mobile.raw.DngMetadata
import com.anycam.mobile.raw.DngMetadataReader
import com.anycam.mobile.raw.RawDecoder
import com.anycam.mobile.raw.RawImage
import com.anycam.mobile.ui.LookAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import kotlin.math.roundToInt

private const val TAG = "AnyCam/Main"

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Decoded state — held for the lifetime of the currently open RAW file.
    @Volatile private var currentRaw: RawImage? = null
    @Volatile private var currentMetadata: DngMetadata? = null
    @Volatile private var currentDepth: DepthMap? = null
    private var depthSourceLabel = "未导入深度：平面回退"
    @Volatile private var bokehEnabled = false
    @Volatile private var bokehOptions = BokehOptions()
    private var bokehCacheRaw: RawImage? = null
    private var bokehCacheDepth: DepthMap? = null
    private var bokehCacheOptions: BokehOptions? = null
    private var bokehCacheRgb: ShortArray? = null
    private var oppoControls: View? = null
    private lateinit var oppoLmtButton: Button
    private lateinit var oppoLuxButton: Button
    private lateinit var bokehToggleButton: Button
    private lateinit var bokehLookButton: Button
    private lateinit var bokehLensButton: Button
    private lateinit var bokehDepthStatus: TextView
    private lateinit var bokehApertureValue: TextView
    private lateinit var bokehApertureBar: SeekBar
    private lateinit var bokehFocusValue: TextView
    private lateinit var bokehFocusBar: SeekBar
    private val advancedResetters = mutableListOf<() -> Unit>()
    @Volatile private var neutralDisplayMatrix: FloatArray? = null
    /** Short description of which colour calibration produced the neutral matrix. */
    @Volatile private var colorSourceLabel: String = ""

    // Render outputs
    @Volatile private var neutralBitmap: Bitmap? = null
    @Volatile private var styledBitmap: Bitmap? = null
    /** The single Bitmap attached to the preview view, redrawn in place to keep zoom. */
    private var previewBitmap: Bitmap? = null

    // User selections
    @Volatile private var currentPreset: LookPreset = Looks.NONE
    @Volatile private var currentStrength: Float = 1f
    @Volatile private var adjustments: Adjustments = Adjustments()
    @Volatile private var exportOptions: ExportOptions = ExportOptions()

    // Generation id to discard stale renders when user slides quickly.
    @Volatile private var renderGeneration = 0
    @Volatile private var renderInFlight = false
    @Volatile private var renderPending = false
    // Bumped on every open; lets a stale open (or a render from the previous photo)
    // detect that it has been superseded and discard its result.
    @Volatile private var openGeneration = 0
    private var renderJob: Job? = null
    private var settleJob: Job? = null
    /** True while a preview render was done at reduced resolution (slider drag). */
    private var pendingFast = false
    /** Cached downsampled source for interactive (low-res) renders. */
    private var interactiveSrcFor: ShortArray? = null
    private var interactiveThumb: Thumb? = null
    private var thumbJob: Job? = null
    private var batchJob: Job? = null

    /** Original DNG/RAW file, kept so "save" can re-decode at full resolution. */
    @Volatile private var currentRawFile: File? = null
    /** Rendered style thumbnails shared by the strip and the full-screen sheet. */
    private val thumbCache = HashMap<String, Bitmap>()
    private var sheetDialog: BottomSheetDialog? = null
    private var exportDialog: BottomSheetDialog? = null
    private val sheetCells = HashMap<String, ImageView>()
    private var sheetAdapter: SheetLookAdapter? = null
    /** Non-null when the all-styles grid is filtered to a single category. */
    private var sheetCategory: String? = null
    /** Same brand/model filter mirrored onto the main horizontal style strip. */
    private var stripFilter: String? = null

    private var isComparing = false
    /** A render was discarded because the user was holding "compare original". */
    @Volatile private var compareDirty = false

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) openRawFile(uri)
    }

    private val openFallbackLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) openRawFile(uri)
    }

    private val batchLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        if (uris.isNotEmpty()) startBatchExport(uris)
    }

    private val batchFallbackLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (!uris.isNullOrEmpty()) startBatchExport(uris)
    }

    private val depthLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) importDepth(uri)
    }

    /** API 28 still needs the legacy runtime storage permission for MediaStore writes. */
    private var pendingWriteAction: (() -> Unit)? = null
    private val writePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingWriteAction
        pendingWriteAction = null
        if (granted) action?.invoke() else toast("需要存储权限才能导出")
    }

    private fun hasWritePermission(): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestWritePermission(action: () -> Unit) {
        pendingWriteAction = action
        writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** True when the system photo picker (with 全部/影集 albums) is available. */
    private fun photoPickerAvailable(): Boolean =
        ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ColorEngine.initialize(applicationContext)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        exportOptions = loadExportOptions()
        setupLooks()
        setupStrength()
        setupAdjustments()
        setupAdvancedControls()
        setupCompare()
        setupButtons()

        // Parse the 5.5 MB OPPO master asset in the background so the first
        // OPPO style switch does not pay the load cost on the render path.
        ioScope.launch {
            runCatching { OppoEngine.load(this@MainActivity) }
            runCatching { X2dEngine.load(this@MainActivity) }
        }
    }

    // ---------------- UI setup ----------------

    private fun setupLooks() {
        val ordered = loadLookOrder()
        val adapter = LookAdapter(ordered) { look -> selectLook(look) }
        adapter.selected = 0
        currentPreset = ordered.firstOrNull() ?: Looks.NONE
        binding.looksList.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.looksList.adapter = adapter
        // Reflect the remembered brand/model filter in the main strip too.
        val savedFilter = prefs.getString("sheet_category", "").orEmpty()
        applyStripFilter(savedFilter.ifBlank { null })

        // Drag-to-reorder: a short hold (not the system ~500 ms long-press)
        // starts a drag, so reordering feels responsive. Persists on drop.
        val ith = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT or
                ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0,
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                if (!stripFilter.isNullOrEmpty()) return false  // no reordering while filtered
                adapter.moveItem(vh.adapterPosition, target.adapterPosition)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun isLongPressDragEnabled(): Boolean = false
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                saveLookOrder()
            }
        })
        ith.attachToRecyclerView(binding.looksList)
        binding.looksList.addOnItemTouchListener(ShortPressDragHelper(binding.looksList, ith))

        // Swipe up on the style strip → 3/4-screen sheet with every style preview.
        // Fires on MOVE (as soon as the threshold is crossed) for a snappy popup,
        // and tolerates a slight horizontal component so a real flick-up is caught.
        var downX = 0f
        var downY = 0f
        var swipeHandled = false
        binding.looksList.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; swipeHandled = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swipeHandled) {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        // Lower threshold + relaxed direction ratio: an upward flick
                        // opens the sheet almost immediately.
                        if (dy < -dp(8) && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.02f) {
                            swipeHandled = true
                            showAllStyles()
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!swipeHandled) {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (dy < -dp(6) && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                            swipeHandled = true
                            showAllStyles()
                        }
                    }
                }
            }
            false // never consume — horizontal scrolling and drag-reorder keep working
        }
        binding.expandStylesButton.setOnClickListener { showAllStyles() }
    }

    private fun selectLook(look: LookPreset) {
        currentPreset = look
        (binding.looksList.adapter as? LookAdapter)?.selectById(look.id)
        applyStrengthToUi(loadStrength(look.id))
        // Switching style → reset all sliders to neutral.
        resetAdjustments(updateStrengthToo = false)
        oppoControls?.visibility = if (look.oppoLook != null) View.VISIBLE else View.GONE
        scheduleRender()
    }

    private fun dp(v: Int): Float = v * resources.displayMetrics.density

    private val prefs by lazy { getSharedPreferences("anycam_prefs", MODE_PRIVATE) }

    private fun loadLookOrder(): MutableList<LookPreset> {
        val byId = Looks.ALL.associateBy { it.id }
        val saved = prefs.getString("look_order", null)
        val result = mutableListOf<LookPreset>()
        saved?.split(",")?.forEach { id ->
            byId[id]?.let { p -> if (result.none { it.id == p.id }) result.add(p) }
        }
        // Append presets added since the order was saved.
        Looks.ALL.forEach { p -> if (result.none { it.id == p.id }) result.add(p) }
        return result
    }

    private fun saveLookOrder() {
        if (!stripFilter.isNullOrEmpty()) return  // filtered strip: keep the global order intact
        val adapter = binding.looksList.adapter as? LookAdapter ?: return
        prefs.edit().putString("look_order", adapter.looks.joinToString(",") { it.id }).apply()
    }

    /** Mirror the all-styles brand/model filter onto the main horizontal strip. */
    private fun applyStripFilter(cat: String?) {
        stripFilter = cat
        val adapter = binding.looksList.adapter as? LookAdapter ?: return
        val full = loadLookOrder()
        val shown = if (cat == null) full
                    else full.filter { it.id == Looks.NONE.id || it.category == cat }
        val currentId = currentPreset.id
        adapter.looks.clear()
        adapter.looks.addAll(shown)
        adapter.notifyDataSetChanged()
        val idx = shown.indexOfFirst { it.id == currentId }
        if (idx >= 0) {
            adapter.selected = idx
        } else {
            // The selected style is hidden by the filter → fall back to the first visible.
            shown.firstOrNull()?.let { selectLook(it) }
        }
    }

    // ---------------- Style ordering (manual drag reorder) ----------------

    /** Apply the sheet's drag-reordered list back to the main strip + persist. */
    private fun applySheetOrder() {
        if (sheetCategory != null) return  // filtered view: don't overwrite the global order
        val order = sheetAdapter?.looks?.toList() ?: return
        val adapter = binding.looksList.adapter as? LookAdapter ?: return
        val currentId = currentPreset.id
        adapter.looks.clear()
        adapter.looks.addAll(order)
        adapter.notifyDataSetChanged()
        adapter.selectById(currentId)
        saveLookOrder()
    }

    // ---------------- Strength (remembered per style) ----------------

    private fun strengthKey(id: String) = "strength_$id"

    private fun loadStrength(id: String): Float =
        prefs.getFloat(strengthKey(id), 1f).coerceIn(0f, 1f)

    private fun applyStrengthToUi(value: Float) {
        val v = value.coerceIn(0f, 1f)
        currentStrength = v
        val p = (v * 100f).roundToInt()
        binding.strengthBar.progress = p
        binding.strengthValue.text = "$p%"
    }

    private fun setupStrength() {
        binding.strengthBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                currentStrength = progress / 100f
                binding.strengthValue.text = "$progress%"
                prefs.edit()
                    .putFloat(strengthKey(currentPreset.id), currentStrength)
                    .apply()
                scheduleRender(fast = true)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        applyStrengthToUi(loadStrength(currentPreset.id))
    }

    // ---------------- Basic adjustments ----------------

    private fun setupAdjustments() {
        configureAdjustBar(binding.exposureBar, 200, 100) { progress ->
            adjustments = adjustments.copy(exposure = (progress - 100) / 50f)
            binding.exposureValue.text =
                String.format(Locale.US, "%+.1f EV", adjustments.exposure)
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.highlightsBar, 200, 100) { progress ->
            adjustments = adjustments.copy(highlights = (progress - 100) / 100f)
            binding.highlightsValue.text = signedPercent(adjustments.highlights)
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.shadowsBar, 200, 100) { progress ->
            adjustments = adjustments.copy(shadows = (progress - 100) / 100f)
            binding.shadowsValue.text = signedPercent(adjustments.shadows)
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.temperatureBar, 200, 100) { progress ->
            adjustments = adjustments.copy(temperature = (progress - 100) / 100f)
            binding.temperatureValue.text = signedPercent(adjustments.temperature)
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.denoiseBar, 100, 0) { progress ->
            adjustments = adjustments.copy(denoise = progress / 100f)
            binding.denoiseValue.text = "$progress"
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.sharpenBar, 100, 0) { progress ->
            adjustments = adjustments.copy(sharpen = progress / 100f)
            binding.sharpenValue.text = "$progress"
            scheduleRender(fast = true)
        }
        configureAdjustBar(binding.vignetteBar, 200, 100) { progress ->
            adjustments = adjustments.copy(vignette = (progress - 100) / 100f)
            binding.vignetteValue.text = signedPercent(adjustments.vignette)
            scheduleRender(fast = true)
        }

        binding.adjustToggle.setOnClickListener {
            val show = binding.adjustScroll.visibility != View.VISIBLE
            binding.adjustScroll.visibility = if (show) View.VISIBLE else View.GONE
            binding.adjustToggle.text =
                if (show) "收起" else getString(R.string.adjust)
        }

        binding.resetAdjustButton.setOnClickListener {
            resetAdjustments(updateStrengthToo = false)
            scheduleRender()
        }
    }

    private fun setupAdvancedControls() {
        val oppo = advancedGroup("OPPO Master · BasicTone")
        oppoControls = oppo
        oppo.visibility = if (currentPreset.oppoLook != null) View.VISIBLE else View.GONE
        addOppoSlider(oppo, "影调") { v -> adjustments = adjustments.copy(oppoTone = v); scheduleRender(fast = true) }
        addOppoSlider(oppo, "饱和度") { v -> adjustments = adjustments.copy(oppoSaturation = v); scheduleRender(fast = true) }
        addOppoSlider(oppo, "冷暖") { v -> adjustments = adjustments.copy(oppoWarmth = v); scheduleRender(fast = true) }
        addOppoSlider(oppo, "青品") { v -> adjustments = adjustments.copy(oppoTint = v); scheduleRender(fast = true) }
        val warmRow = advancedSliderRow("暖调", 100, 80, 0, "%") { progress ->
            adjustments = adjustments.copy(oppoWarmRetention = progress / 100f)
            scheduleRender(fast = true)
        }
        oppo.addView(warmRow.first)
        advancedResetters += {
            warmRow.third.progress = 80
            warmRow.second.text = "80%"
        }
        oppoLmtButton = Button(this).apply {
            setOnClickListener {
                showChoices(this, listOf("自动") + (0..5).map { "LMT $it" }) { i ->
                    adjustments = adjustments.copy(oppoLmt = i - 1)
                    updateOppoLabels()
                    scheduleRender()
                }
            }
        }
        oppo.addView(oppoLmtButton)
        oppoLuxButton = Button(this).apply {
            setOnClickListener {
                val luxValues = listOf(50f, 200f, 400f, 800f)
                showChoices(this, luxValues.map { "Lux ${it.toInt()}" }) { i ->
                    adjustments = adjustments.copy(oppoLux = luxValues[i])
                    updateOppoLabels()
                    scheduleRender()
                }
            }
        }
        oppo.addView(oppoLuxButton)
        updateOppoLabels()

        val bokeh = advancedGroup("线性光深度散景")
        bokehToggleButton = Button(this).apply {
            setOnClickListener {
                bokehEnabled = !bokehEnabled
                if (bokehEnabled && currentDepth == null) {
                    toast("未导入深度：使用对焦平面回退，不会产生虚化")
                }
                bokehChanged()
            }
        }
        bokeh.addView(bokehToggleButton)
        bokeh.addView(Button(this).apply {
            text = "导入米制 NPY / 灰度深度图"
            setOnClickListener { depthLauncher.launch(arrayOf("*/*")) }
        })
        bokehDepthStatus = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 12f
        }
        bokeh.addView(bokehDepthStatus)
        bokehLookButton = Button(this).apply {
            setOnClickListener {
                val looks = BokehLook.values()
                showChoices(this, looks.map { it.label }) { i ->
                    bokehOptions = bokehOptions.copy(look = looks[i])
                    bokehChanged()
                }
            }
        }
        bokeh.addView(bokehLookButton)
        bokehLensButton = Button(this).apply {
            setOnClickListener {
                val lenses = listOf(35f to 1.4f, 50f to 1.4f, 85f to 1.4f, 135f to 1.8f)
                showChoices(this, lenses.map { "${it.first.toInt()} mm f/${it.second}" }) { i ->
                    bokehOptions = bokehOptions.copy(focalMm = lenses[i].first, fNumber = lenses[i].second)
                    bokehChanged()
                }
            }
        }
        bokeh.addView(bokehLensButton)

        val apertureRow = advancedSliderRow("光圈 f/", 213, ((bokehOptions.fNumber * 10f).roundToInt() - 7).coerceIn(0, 213)) { progress ->
            bokehOptions = bokehOptions.copy(fNumber = (progress + 7) / 10f)
            bokehChanged()
        }
        bokehApertureValue = apertureRow.second
        bokehApertureBar = apertureRow.third
        bokeh.addView(apertureRow.first)
        val focusRow = advancedSliderRow("对焦距离", 200, 0) { progress ->
            bokehOptions = bokehOptions.copy(focusM = if (progress == 0) null else progress / 10f)
            bokehChanged()
        }
        bokehFocusValue = focusRow.second
        bokehFocusBar = focusRow.third
        bokeh.addView(focusRow.first)
        refreshBokehUi()
    }

    private fun advancedGroup(title: String): LinearLayout {
        val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        group.addView(sectionLabel(title))
        binding.adjustPanel.addView(group)
        return group
    }

    private fun addOppoSlider(group: LinearLayout, label: String, onChange: (Float) -> Unit) {
        val row = advancedSliderRow(label, 200, 100, -100) { progress -> onChange((progress - 100).toFloat()) }
        group.addView(row.first)
        advancedResetters += {
            row.third.progress = 100
            row.second.text = "0"
        }
    }

    /** Returns row, numeric value and bar so both user edits and resets stay in sync. */
    private fun advancedSliderRow(
        label: String,
        max: Int,
        initial: Int,
        displayOffset: Int = 0,
        suffix: String = "",
        onChange: (Int) -> Unit,
    ): Triple<LinearLayout, TextView, SeekBar> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
        }, LinearLayout.LayoutParams(dp(76).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        val value = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            gravity = Gravity.END
        }
        val bar = SeekBar(this).apply {
            this.max = max
            progress = initial
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    value.text = "${progress + displayOffset}$suffix"
                    onChange(progress)
                    refreshBokehUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        row.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(value, LinearLayout.LayoutParams(dp(64).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        value.text = "${initial + displayOffset}$suffix"
        return Triple(row, value, bar)
    }

    private fun showChoices(anchor: View, labels: List<String>, onSelect: (Int) -> Unit) {
        val menu = android.widget.PopupMenu(this, anchor)
        labels.forEachIndexed { i, label -> menu.menu.add(0, i, i, label) }
        menu.setOnMenuItemClickListener { item -> onSelect(item.itemId); true }
        menu.show()
    }

    private fun updateOppoLabels() {
        if (!::oppoLmtButton.isInitialized || !::oppoLuxButton.isInitialized) return
        oppoLmtButton.text = if (adjustments.oppoLmt < 0) "LMT：自动" else "LMT：${adjustments.oppoLmt}"
        oppoLuxButton.text = "Lux：${adjustments.oppoLux.roundToInt()}"
    }

    private fun refreshBokehUi() {
        if (!::bokehToggleButton.isInitialized) return
        bokehToggleButton.text = if (bokehEnabled) "散景：开" else "散景：关"
        bokehDepthStatus.text = depthSourceLabel
        bokehLookButton.text = "光斑：${bokehOptions.look.label}"
        bokehLensButton.text = "镜头：${bokehOptions.focalMm.roundToInt()} mm"
        val apertureProgress = ((bokehOptions.fNumber * 10f).roundToInt() - 7).coerceIn(0, 213)
        if (bokehApertureBar.progress != apertureProgress) bokehApertureBar.progress = apertureProgress
        val focusProgress = bokehOptions.focusM?.let { (it * 10f).roundToInt().coerceIn(1, 200) } ?: 0
        if (bokehFocusBar.progress != focusProgress) bokehFocusBar.progress = focusProgress
        bokehApertureValue.text = String.format(Locale.US, "%.1f", bokehOptions.fNumber)
        bokehFocusValue.text = bokehOptions.focusM?.let { String.format(Locale.US, "%.1f m", it) } ?: "自动"
    }

    private fun invalidateBokehCache() {
        bokehCacheRaw = null
        bokehCacheDepth = null
        bokehCacheOptions = null
        bokehCacheRgb = null
    }

    private fun bokehChanged() {
        invalidateBokehCache()
        refreshBokehUi()
        scheduleRender()
    }

    /** Reset all adjustment sliders to their neutral positions. */
    private fun resetAdjustments(updateStrengthToo: Boolean) {
        // Keep the file-derived OPPO scene CCT; only user sliders are reset.
        adjustments = Adjustments(
            oppoSceneCct = adjustments.oppoSceneCct,
            sceneBaselineEv = adjustments.sceneBaselineEv,
        )
        binding.exposureBar.progress = 100
        binding.exposureValue.text = "0.0 EV"
        binding.highlightsBar.progress = 100
        binding.highlightsValue.text = "0"
        binding.shadowsBar.progress = 100
        binding.shadowsValue.text = "0"
        binding.temperatureBar.progress = 100
        binding.temperatureValue.text = "0"
        binding.denoiseBar.progress = 0
        binding.denoiseValue.text = "0"
        binding.sharpenBar.progress = 0
        binding.sharpenValue.text = "0"
        binding.vignetteBar.progress = 100
        binding.vignetteValue.text = "0"
        advancedResetters.forEach { it() }
        updateOppoLabels()
        if (updateStrengthToo) applyStrengthToUi(1f)
    }

    private fun configureAdjustBar(bar: SeekBar, max: Int, initial: Int, onChange: (Int) -> Unit) {
        bar.max = max
        bar.progress = initial
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun signedPercent(v: Float): String =
        String.format(Locale.US, "%d", (v * 100f).roundToInt())

    private fun setupCompare() {
        // Allow zooming up to 400%; minimum is computed from the image aspect.
        binding.preview.maximumScale = 4f

        binding.preview.onCompareStart = {
            if (neutralBitmap != null) {
                isComparing = true
                showPreview(neutralBitmap)
                binding.comparePill.visibility = View.VISIBLE
            }
        }
        binding.preview.onCompareEnd = {
            if (isComparing) {
                isComparing = false
                showPreview(styledBitmap ?: neutralBitmap)
                binding.comparePill.visibility = View.GONE
                // While the original was showing we may have discarded a newer render;
                // re-run it so the styled view reflects the latest sliders.
                if (compareDirty) {
                    compareDirty = false
                    scheduleRender()
                }
            }
        }
    }

    /**
     * Shows [bmp] in the preview without resetting zoom/pan.
     *
     * We draw into ONE persistent Bitmap rather than calling setImageBitmap again:
     * re-setting the drawable makes PhotoView recompute its base matrix, which drifted
     * on every style switch and shrank the image a little each time.
     */
    private fun showPreview(bmp: Bitmap?) {
        bmp ?: return
        val cur = previewBitmap
        if (cur != null && !cur.isRecycled &&
            cur.width == bmp.width && cur.height == bmp.height &&
            binding.preview.drawable != null
        ) {
            android.graphics.Canvas(cur).drawBitmap(bmp, 0f, 0f, null)
            binding.preview.invalidate()
            return
        }
        // First image (or different size): install a fresh mutable copy.
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        val mutable = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: bmp
        previewBitmap = mutable
        binding.preview.setImageBitmap(mutable)
        binding.preview.post { applyMinimumScale() }
    }

    /**
     * Minimum zoom keeps the image at least as wide as the screen, so it can never
     * be shrunk into a small floating rectangle.
     */
    private fun applyMinimumScale() {
        val d = binding.preview.drawable ?: return
        val iw = d.intrinsicWidth.toFloat()
        val ih = d.intrinsicHeight.toFloat()
        val vw = binding.preview.width.toFloat()
        val vh = binding.preview.height.toFloat()
        if (iw <= 0f || ih <= 0f || vw <= 0f || vh <= 0f) return

        // PhotoView scale 1 == fit-inside. Scale that makes the image fill the width:
        val fit = minOf(vw / iw, vh / ih)
        val widthFill = vw / (iw * fit)
        val min = widthFill.coerceAtLeast(1f)
        binding.preview.minimumScale = min
        if (binding.preview.scale < min) {
            binding.preview.setScale(min, false)
        }
    }

    private fun setupButtons() {
        binding.openButton.setOnClickListener { launchOpenFile() }
        binding.openBigButton.setOnClickListener { launchOpenFile() }
        binding.saveButton.setOnClickListener { showExportDialog() }
        binding.batchButton.setOnClickListener {
            if (photoPickerAvailable()) {
                batchLauncher.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                    ),
                )
            } else {
                batchFallbackLauncher.launch(
                arrayOf(
                "image/x-adobe-dng",
                "image/dng",
                "image/x-canon-cr2", "image/x-canon-cr3",
                "image/x-nikon-nef",
                "image/x-sony-arw", "image/x-sony-sr2",
                "image/x-fuji-raf",
                "image/x-olympus-orf",
                "image/x-panasonic-rw2",
                "image/x-pentax-pef",
                "image/x-samsung-srw",
                "image/x-sigma-x3f",
                "image/raw",
            )
            )
            }
        }
    }

    // ---------------- File opening ----------------

    private fun launchOpenFile() {
        // Prefer the system photo picker (has a 全部/影集/RAW album tab) for easy import;
        // fall back to a document picker filtered to RAW MIME types on older devices.
        if (photoPickerAvailable()) {
            openFileLauncher.launch(
                androidx.activity.result.PickVisualMediaRequest(
                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                ),
            )
        } else {
            openFallbackLauncher.launch(
            arrayOf(
                "image/x-adobe-dng",
                "image/dng",
                "image/x-canon-cr2", "image/x-canon-cr3",
                "image/x-nikon-nef",
                "image/x-sony-arw", "image/x-sony-sr2",
                "image/x-fuji-raf",
                "image/x-olympus-orf",
                "image/x-panasonic-rw2",
                "image/x-pentax-pef",
                "image/x-samsung-srw",
                "image/x-sigma-x3f",
                "image/raw",
            )
        )
        }
    }

    private fun photoFocal(meta: DngMetadata?): Float? =
        meta?.focalLength35mm?.takeIf { it.isFinite() && it > 0f }

    private data class BokehSnapshot(
        val enabled: Boolean,
        val options: BokehOptions,
        val depth: DepthMap?,
    )

    /** Immutable copy so background export isn't affected by live UI edits. */
    private fun bokehSnapshot() = BokehSnapshot(bokehEnabled, bokehOptions, currentDepth)

    private fun applyBokeh(
        rgb: ShortArray,
        width: Int,
        height: Int,
        photoFocalMm: Float?,
        snap: BokehSnapshot,
    ): ShortArray {
        if (!snap.enabled) return rgb
        return BokehEngine.apply(
            rgb, width, height, snap.depth,
            snap.options.copy(photoFocalMm = photoFocalMm),
        )
    }

    private fun previewRgb(raw: RawImage, photoFocalMm: Float?): ShortArray {
        if (!bokehEnabled) return raw.linearRgb
        val depth = currentDepth
        val options = bokehOptions.copy(photoFocalMm = photoFocalMm)
        val cached = bokehCacheRgb
        if (cached != null && bokehCacheRaw === raw && bokehCacheDepth === depth && bokehCacheOptions == options) {
            return cached
        }
        val rendered = BokehEngine.apply(raw.linearRgb, raw.width, raw.height, depth, options)
        bokehCacheRaw = raw
        bokehCacheDepth = depth
        bokehCacheOptions = options
        bokehCacheRgb = rendered
        return rendered
    }

    private fun importDepth(uri: Uri) {
        setLoading(true, "正在导入深度…")
        ioScope.launch {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("无法读取深度文件")
                val isNpy = bytes.size > 6 && bytes[0] == 0x93.toByte() &&
                    bytes[1] == 'N'.code.toByte() && bytes[2] == 'U'.code.toByte() &&
                    bytes[3] == 'M'.code.toByte() && bytes[4] == 'P'.code.toByte() &&
                    bytes[5] == 'Y'.code.toByte()
                val imported: DepthMap
                val source: String
                if (isNpy) {
                    imported = DepthMap.readNpy(bytes)
                    source = "米制 NPY · ${imported.width}×${imported.height}"
                } else {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IllegalArgumentException("不是有效的 NPY 或灰度图像")
                    try {
                        val pixels = IntArray(bmp.width * bmp.height)
                        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                        val gray = ByteArray(pixels.size)
                        for (i in pixels.indices) {
                            val c = pixels[i]
                            val y = (299 * ((c ushr 16) and 0xFF) + 587 * ((c ushr 8) and 0xFF) +
                                114 * (c and 0xFF)) / 1000
                            gray[i] = y.toByte()
                        }
                        imported = DepthMap.fromGray8(bmp.width, bmp.height, gray)
                        source = "灰度深度映射 0.1–20 m · ${imported.width}×${imported.height}"
                    } finally {
                        bmp.recycle()
                    }
                }
                withContext(Dispatchers.Main) {
                    currentDepth = imported
                    depthSourceLabel = source
                    bokehEnabled = true
                    invalidateBokehCache()
                    refreshBokehUi()
                    setLoading(false, null)
                    scheduleRender()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    setLoading(false, null)
                    toast("深度导入失败：${t.message ?: "未知错误"}")
                }
            }
        }
    }

    private fun openRawFile(uri: android.net.Uri) {
        // A newer open supersedes any older one, and any in-flight slider render from the
        // previous photo must not publish over the new image.
        val openGen = ++openGeneration
        ++renderGeneration
        setLoading(true, getString(R.string.loading_copying))
        binding.emptyState.visibility = View.GONE

        ioScope.launch {
            currentRawFile?.let { runCatching { it.delete() } }
            currentRawFile = null
            var cachedFile: File? = null
            var keep = false
            try {
                // 1. Copy SAF URI to a real file (the native decoder needs a seekable path).
                val decoder = RawDecoder(this@MainActivity)
                cachedFile = decoder.importSaf(uri)

                // 2. Parse DNG metadata (memory-mapped, fast). Non-DNG formats such as
                //    CR3/ARW/RAF have no TIFF tags for us — fall back to a bundled DCP.
                withContext(Dispatchers.Main) {
                    setLoading(true, getString(R.string.loading_parsing))
                }
                val meta = runCatching {
                    DngMetadataReader(cachedFile).use { it.read() }
                }.getOrNull()

                // Scene CCT from the file's as-shot WB drives OPPO's CCM region and
                // X9U target-matrix selection; fall back to 5500 K when unavailable.
                val sceneCct = meta?.let { SourceCalibrator.sceneCct(it) } ?: 5500f
                withContext(Dispatchers.Main) {
                    adjustments = adjustments.copy(
                        oppoSceneCct = sceneCct,
                        sceneBaselineEv = meta?.baselineExposure ?: 0f,
                    )
                }

                // 3. Decode RAW (the slow part).
                withContext(Dispatchers.Main) {
                    setLoading(true, getString(R.string.loading_decoding))
                }
                // Full-quality demosaic (half_size=0) so the preview matches the
                // export exactly. LibRaw's half_size mode skips AHD and produces
                // false colour (e.g. green fringes) on fine high-contrast detail
                // such as thin black text; maxDim still caps the stored size.
                val raw = decoder.decode(cachedFile, halfSize = false, maxDim = 2048, quality = 1)
                decoder.close()
                OppoEngine.load(this@MainActivity)
                invalidateBokehCache()

                // 4. Build the colour matrix. Prefer the file's own DNG matrices (most
                //    accurate, per-file). Otherwise auto-match a bundled DCP by the
                //    camera make/model reported by the decoder.
                val dcp = DcpProfiles.match(
                    this@MainActivity,
                    meta?.make ?: raw.make,
                    meta?.model ?: raw.model,
                )
                val dngMatrix = meta?.let { SourceCalibrator.buildNeutralDisplayMatrix(it) }
                // Non-DNG files (CR2/NEF/ARW/RAF) have no DNG matrices we can use — keep
                // the bundled DCP for those. Everything else goes through LibRaw's own
                // camera->sRGB matrix, which is what its internal converter uses and thus
                // handles DNGs whose matrices sit in the thumbnail IFD (e.g. DJI).
                val dcpMatrix = if (dngMatrix == null) dcp?.matrix else null
                val neutralDisplay = dcpMatrix ?: raw.rgbCam ?: dngMatrix
                val sourceLabel = when {
                    dcpMatrix != null -> "DCP · ${dcp!!.name}"
                    raw.rgbCam != null && dcp != null -> "LibRaw 矩阵（DCP 已匹配）"
                    raw.rgbCam != null -> "LibRaw 矩阵"
                    dngMatrix != null -> "DNG 内置矩阵"
                    else -> "默认矩阵"
                }

                // 5. Render neutral + styled bitmaps.
                withContext(Dispatchers.Main) {
                    setLoading(true, getString(R.string.loading_rendering))
                }
                val adj = adjustments
                val renderRgb = previewRgb(raw, photoFocal(meta))
                val neutral = ColorEngine.renderNeutral(
                    renderRgb, raw.width, raw.height, neutralDisplay, adj,
                )
                val styled = if (currentPreset.id == "none" && currentStrength >= 1f) {
                    neutral
                } else {
                    ColorEngine.renderStyled(
                        renderRgb, raw.width, raw.height,
                        neutralDisplay, currentPreset, currentStrength, adj,
                    )
                }
                val hist = computeHistogram(styled)

                // 6. Publish state on main thread.
                withContext(Dispatchers.Main) {
                    // Superseded by a newer open — drop this result instead of publishing it.
                    if (openGen != openGeneration) {
                        if (!neutral.isRecycled) neutral.recycle()
                        if (styled !== neutral && !styled.isRecycled) styled.recycle()
                        return@withContext
                    }
                    // Release previous state
                    neutralBitmap?.recycle()
                    styledBitmap?.let { if (it !== neutralBitmap) it.recycle() }

                    currentRaw = raw
                    currentMetadata = meta
                    currentRawFile = cachedFile
                    keep = true
                    neutralDisplayMatrix = neutralDisplay
                    colorSourceLabel = sourceLabel
                    neutralBitmap = neutral
                    styledBitmap = styled

                    // New photo: drop the old preview bitmap so zoom resets to fit.
                    previewBitmap?.let { if (!it.isRecycled) it.recycle() }
                    previewBitmap = null
                    showPreview(styled)
                    binding.histogram.setData(hist.first, hist.second, hist.third)
                    binding.histogram.visibility = View.VISIBLE
                    binding.bottomPanel.visibility = View.VISIBLE
                    binding.saveButton.isEnabled = true
                    updatePhotoInfo()
                    setLoading(false, null)
                    startThumbnails(raw, neutralDisplay)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setLoading(false, null)
                    // A failed open must not leave the previous photo's state behind:
                    // its cached file was already deleted, so exporting it would fail.
                    if (openGen == openGeneration) {
                        val oldNeutral = neutralBitmap
                        val oldStyled = styledBitmap
                        neutralBitmap = null
                        styledBitmap = null
                        oldNeutral?.let { if (!it.isRecycled) it.recycle() }
                        oldStyled?.let { if (it !== oldNeutral && !it.isRecycled) it.recycle() }
                        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
                        previewBitmap = null
                        binding.preview.setImageDrawable(null)
                        currentRaw = null
                        currentMetadata = null
                        neutralDisplayMatrix = null
                        colorSourceLabel = ""
                        invalidateBokehCache()
                        thumbJob?.cancel()
                        thumbCache.clear()
                        (binding.looksList.adapter as? LookAdapter)?.clearThumbs()
                        sheetCells.values.forEach { it.setImageDrawable(null) }
                        binding.histogram.visibility = View.GONE
                        binding.bottomPanel.visibility = View.GONE
                        binding.saveButton.isEnabled = false
                        updatePhotoInfo()
                    }
                    binding.emptyState.visibility = View.VISIBLE
                    toast(getString(R.string.open_failed, e.message ?: "未知错误"))
                }
            } finally {
                // Keep the source file for full-resolution export; drop it on failure.
                if (!keep) runCatching { cachedFile?.delete() }
            }
        }
    }

    // ---------------- Histogram ----------------

    private fun computeHistogram(bmp: Bitmap): Triple<IntArray, IntArray, IntArray> {
        val r = IntArray(256)
        val g = IntArray(256)
        val b = IntArray(256)
        val step = maxOf(1, maxOf(bmp.width, bmp.height) / 768)
        val row = IntArray(bmp.width)
        var y = 0
        while (y < bmp.height) {
            bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
            var x = 0
            while (x < bmp.width) {
                val c = row[x]
                r[(c ushr 16) and 0xFF]++
                g[(c ushr 8) and 0xFF]++
                b[c and 0xFF]++
                x += step
            }
            y += step
        }
        return Triple(r, g, b)
    }

    // ---------------- Preset thumbnails ----------------

    private class Thumb(val rgb: ShortArray, val w: Int, val h: Int)

    /** Nearest-neighbour downsample of interleaved RGB16 for cheap thumbnail rendering. */
    private fun downsampleRgb16(src: ShortArray, w: Int, h: Int, maxDim: Int): Thumb {
        if (w <= maxDim && h <= maxDim) return Thumb(src, w, h)
        val scale = maxDim.toFloat() / maxOf(w, h)
        val dw = (w * scale).toInt().coerceAtLeast(1)
        val dh = (h * scale).toInt().coerceAtLeast(1)
        val out = ShortArray(dw * dh * 3)
        for (dy in 0 until dh) {
            val sy = dy * h / dh
            for (dx in 0 until dw) {
                val sx = dx * w / dw
                val s = (sy * w + sx) * 3
                val d = (dy * dw + dx) * 3
                out[d] = src[s]
                out[d + 1] = src[s + 1]
                out[d + 2] = src[s + 2]
            }
        }
        return Thumb(out, dw, dh)
    }

    /** Renders a small preview of every preset from the current photo. */
    private fun startThumbnails(raw: RawImage, neutralDisplay: FloatArray?) {
        thumbJob?.cancel()
        val adapter = binding.looksList.adapter as? LookAdapter ?: return
        adapter.clearThumbs()
        thumbCache.clear()
        sheetCells.values.forEach { it.setImageDrawable(null) }

        val thumb = downsampleRgb16(previewRgb(raw, photoFocal(currentMetadata)), raw.width, raw.height, 200)
        val data = thumb.rgb
        val tw = thumb.w
        val th = thumb.h
        // Render every style (not just the currently filtered strip) so that
        // switching the brand filter always has previews ready.
        val looks = loadLookOrder()
        // Thumbnails always render at neutral adjustments so a style preview is
        // never tinted by the user's last exposure/highlight/etc. tweak.
        // Thumbnails should use the same file-derived CCT as the live preview.
        val adj = Adjustments(
            oppoSceneCct = adjustments.oppoSceneCct,
            sceneBaselineEv = adjustments.sceneBaselineEv,
        )

        thumbJob = ioScope.launch {
            // Render the whole strip in parallel; thumbnails are small, so this mostly
            // hides per-style setup cost (OPPO LUT/affine) behind the other styles.
            val futures = looks.map { look ->
                RenderPool.exec.submit(Callable {
                    look to try {
                        ColorEngine.renderStyled(
                            data, tw, th, neutralDisplay, look, loadStrength(look.id), adj,
                        )
                    } catch (_: Exception) {
                        null
                    }
                })
            }
            var cancelled = false
            for (future in futures) {
                val result = try { future.get() } catch (_: Exception) { continue }
                val bmp = result.second ?: continue
                // A new photo is loading — collect and drop every pending thumbnail
                // instead of leaking the bitmaps that are still being produced.
                if (cancelled) {
                    if (!bmp.isRecycled) bmp.recycle()
                    continue
                }
                try {
                    withContext(Dispatchers.Main) {
                        adapter.setThumb(result.first.id, bmp)
                        thumbCache[result.first.id] = bmp
                        sheetCells[result.first.id]?.setImageBitmap(bmp)
                    }
                } catch (ce: CancellationException) {
                    if (!bmp.isRecycled) bmp.recycle()
                    cancelled = true
                }
            }
        }
    }

    // ---------------- Re-rendering on param change ----------------

    /**
     * [fast] renders at a reduced resolution for immediate slider feedback; a full
     * resolution render is scheduled automatically once the user stops dragging.
     */
    private fun scheduleRender(fast: Boolean = false) {
        val raw = currentRaw ?: return
        val neutralDisplay = neutralDisplayMatrix
        val preset = currentPreset
        val strength = currentStrength
        val adj = adjustments

        if (!fast) settleJob?.cancel()
        val generation = ++renderGeneration
        if (renderInFlight) {
            // Coalesce: let the running render finish (it will be discarded) and
            // re-render once with the latest parameters. Serialising renders caps
            // peak memory use while the user drags a slider.
            renderPending = true
            pendingFast = pendingFast || fast
            return
        }
        renderInFlight = true
        pendingFast = false

        renderJob = ioScope.launch {
            var styled: Bitmap? = null
            var renderedFast = false
            try {
                val src = if (fast) {
                    renderedFast = true
                    interactiveSource(raw)
                } else {
                    Thumb(previewRgb(raw, photoFocal(currentMetadata)), raw.width, raw.height)
                }
                styled = ColorEngine.renderStyled(
                    src.rgb, src.w, src.h,
                    neutralDisplay, preset, strength, adj,
                )
                val hist = computeHistogram(styled)
                // NonCancellable: the bitmap must still be recycled if the activity
                // is being torn down, otherwise every cancelled render leaks a bitmap.
                withContext(Dispatchers.Main + NonCancellable) {
                    val bmp = styled ?: return@withContext
                    if (generation == renderGeneration && !isComparing && !isDestroyed) {
                        val old = styledBitmap
                        styledBitmap = bmp
                        showPreview(bmp)
                        binding.histogram.setData(hist.first, hist.second, hist.third)
                        if (old != null && old !== bmp && old !== neutralBitmap) {
                            old.recycle()
                        }
                    } else if (!bmp.isRecycled) {
                        // Stale render or currently comparing — discard. Remember if we
                        // dropped a current render so compare-end can re-run it.
                        if (generation == renderGeneration && isComparing) compareDirty = true
                        bmp.recycle()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Render failed", t)
                styled?.let { if (!it.isRecycled && it !== styledBitmap) it.recycle() }
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    renderInFlight = false
                    val again = renderPending && !isDestroyed
                    val againFast = pendingFast
                    renderPending = false
                    pendingFast = false
                    if (again) {
                        scheduleRender(againFast)
                    } else if (renderedFast && generation == renderGeneration && !isDestroyed) {
                        scheduleSettle()
                    }
                }
            }
        }
    }

    /** Re-renders at full preview resolution once slider interaction has paused. */
    private fun scheduleSettle() {
        settleJob?.cancel()
        settleJob = ioScope.launch {
            delay(280)
            withContext(Dispatchers.Main) {
                if (!isDestroyed && !renderInFlight) scheduleRender()
            }
        }
    }

    /** Downsampled preview source reused across fast slider renders. */
    private fun interactiveSource(raw: RawImage): Thumb {
        val full = previewRgb(raw, photoFocal(currentMetadata))
        val cached = interactiveThumb
        if (cached != null && interactiveSrcFor === full) return cached
        val thumb = downsampleRgb16(full, raw.width, raw.height, 1200)
        interactiveSrcFor = full
        interactiveThumb = thumb
        return thumb
    }

    // ---------------- Export settings ----------------

    private fun loadExportOptions(): ExportOptions {
        val fmt = runCatching {
            ExportFormat.valueOf(prefs.getString("export_format", ExportFormat.JPEG.name)!!)
        }.getOrDefault(ExportFormat.JPEG)
        return ExportOptions(
            format = fmt,
            maxDim = prefs.getInt("export_max_dim", 0),
            jpegQuality = prefs.getInt("export_quality", 95),
        )
    }

    private fun saveExportOptions(o: ExportOptions) {
        prefs.edit()
            .putString("export_format", o.format.name)
            .putInt("export_max_dim", o.maxDim)
            .putInt("export_quality", o.jpegQuality)
            .apply()
    }

    private fun showExportDialog() {
        if (currentRaw == null) {
            toast(getString(R.string.no_photo))
            return
        }
        val pad = dp(16).toInt()
        var format = exportOptions.format
        var maxDim = exportOptions.maxDim
        var quality = exportOptions.jpegQuality

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF20E0E0E.toInt())
            setPadding(pad, dp(14).toInt(), pad, dp(18).toInt())
        }

        root.addView(TextView(this).apply {
            text = "导出设置"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
        })

        root.addView(sectionLabel("分辨率"))

        val resValues = listOf(0, 4096, 2048)
        val resRow = chipRow(
            listOf("原尺寸", "4096", "2048"),
            resValues.indexOf(maxDim).coerceAtLeast(0),
        ) { i -> maxDim = resValues[i] }
        root.addView(resRow)

        root.addView(sectionLabel("格式"))

        // Quality row is declared first so the format chips can toggle its visibility.
        val qualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        qualityRow.addView(TextView(this).apply {
            text = "JPEG 质量"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 12f
        }, LinearLayout.LayoutParams(dp(64).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))

        val qualityValue = TextView(this).apply {
            text = "$quality"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            gravity = Gravity.END
        }
        val qualityBar = SeekBar(this).apply {
            max = 100
            progress = quality
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    quality = progress.coerceIn(1, 100)
                    qualityValue.text = "$quality"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        qualityRow.addView(qualityBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(8).toInt()
            rightMargin = dp(8).toInt()
        })
        qualityRow.addView(qualityValue, LinearLayout.LayoutParams(dp(36).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        qualityRow.visibility = if (format == ExportFormat.JPEG || format == ExportFormat.UHDR_JPEG) View.VISIBLE else View.GONE

        val fmtRow = chipRow(
            listOf("JPEG", "Ultra HDR", "PNG16", "HLG PNG", "TIFF16"),
            format.ordinal,
        ) { i ->
            format = ExportFormat.values()[i]
            qualityRow.visibility = if (format == ExportFormat.JPEG || format == ExportFormat.UHDR_JPEG) View.VISIBLE else View.GONE
        }
        root.addView(fmtRow)
        root.addView(qualityRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8).toInt() })

        val exportBtn = Button(this).apply {
            text = "导出"
            isAllCaps = false
            setTextColor(0xFF1A1A1A.toInt())
            textSize = 15f
            background = GradientDrawable().apply {
                cornerRadius = dp(12)
                setColor(0xFFFFD479.toInt())
            }
            setOnClickListener {
                val opts = ExportOptions(format, maxDim, quality)
                exportOptions = opts
                saveExportOptions(opts)
                exportDialog?.dismiss()
                exportCurrent(opts)
            }
        }
        root.addView(exportBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48).toInt(),
        ).apply { topMargin = dp(20).toInt() })

        val dlg = BottomSheetDialog(this)
        dlg.setContentView(root)
        dlg.setOnDismissListener { exportDialog = null }
        exportDialog = dlg
        dlg.show()
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(0x99FFFFFF.toInt())
        textSize = 12f
        setPadding(0, dp(14).toInt(), 0, dp(8).toInt())
    }

    /** Builds a row of equal-width selectable chips; [onSelect] receives the index. */
    private fun chipRow(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chips = ArrayList<TextView>()
        fun refresh(sel: Int) {
            chips.forEachIndexed { i, tv ->
                val on = i == sel
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(18)
                    setColor(if (on) 0xFFFFD479.toInt() else 0x22FFFFFF)
                    setStroke(dp(1).toInt().coerceAtLeast(1), if (on) 0xFFFFD479.toInt() else 0x55FFFFFF)
                }
                tv.setTextColor(if (on) 0xFF1A1A1A.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        labels.forEachIndexed { i, label ->
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(8).toInt(), dp(8).toInt(), dp(8).toInt(), dp(8).toInt())
                setOnClickListener {
                    refresh(i)
                    onSelect(i)
                }
            }
            chips.add(tv)
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6).toInt()
            })
        }
        refresh(selected)
        return row
    }

    // ---------------- Export ----------------

    private fun exportCurrent(opts: ExportOptions) {
        val srcFile = currentRawFile ?: run {
            toast(getString(R.string.no_photo)); return
        }
        if (!hasWritePermission()) {
            requestWritePermission { exportCurrent(opts) }
            return
        }
        val meta = currentMetadata
        val preset = currentPreset
        val strength = currentStrength
        val adj = adjustments
        val nd = neutralDisplayMatrix
        val bokeh = bokehSnapshot()
        if (opts.format == ExportFormat.UHDR_JPEG && preset.oppoLook == null) {
            toast("Ultra HDR 需要使用 OPPO 大师风格")
            return
        }
        if (opts.format == ExportFormat.HLG_PNG16 &&
            preset.oppoLook == null && preset.x2dLook == null
        ) {
            toast("HLG 需要使用 OPPO 大师或哈苏 X2D 风格")
            return
        }

        binding.saveButton.isEnabled = false
        setLoading(true, "正在导出…")

        ioScope.launch {
            var dims = ""
            try {
                val decoder = RawDecoder(this@MainActivity)
                val raw = try {
                    decoder.decode(srcFile, halfSize = false, maxDim = opts.maxDim)
                } finally {
                    decoder.close()
                }
                dims = "${raw.width}×${raw.height}"

                exportDecoded(raw, meta, nd, opts, preset, strength, adj, bokeh)

                withContext(Dispatchers.Main) {
                    setLoading(false, null)
                    binding.saveButton.isEnabled = true
                    toast("已导出 $dims（${opts.format.label}）")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Export failed", t)
                withContext(Dispatchers.Main) {
                    setLoading(false, null)
                    binding.saveButton.isEnabled = true
                    toast(getString(R.string.capture_failed, t.message ?: "未知错误"))
                }
            }
        }
    }

    private fun oppoParams(preset: LookPreset, strength: Float, adj: Adjustments) = OppoParams(
        look = preset.oppoLook!!,
        lmt = adj.oppoLmt,
        tone = adj.oppoTone,
        saturation = adj.oppoSaturation,
        warmth = adj.oppoWarmth,
        tint = adj.oppoTint,
        lux = adj.oppoLux,
        exposure = adj.exposure + adj.sceneBaselineEv,
        temperature = adj.temperature,
        strength = strength,
        cct = adj.oppoSceneCct,
    )

    /** Shared full-resolution export path for single and batch renders. */
    private fun exportDecoded(
        raw: RawImage,
        meta: DngMetadata?,
        neutralDisplay: FloatArray?,
        opts: ExportOptions,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments,
        bokeh: BokehSnapshot,
        suffix: String = "",
    ) {
        if (preset.oppoLook != null) OppoEngine.load(this)
        val rgb = applyBokeh(raw.linearRgb, raw.width, raw.height, photoFocal(meta), bokeh)
        when (opts.format) {
            ExportFormat.JPEG -> {
                val bmp = if (preset.id == "none" || strength <= 0f) {
                    ColorEngine.renderNeutral(rgb, raw.width, raw.height, neutralDisplay, adj)
                } else {
                    ColorEngine.renderStyled(rgb, raw.width, raw.height, neutralDisplay, preset, strength, adj)
                }
                try {
                    CaptureSaver.saveJpeg(this, bmp, opts.jpegQuality, meta, preset, strength, suffix)
                } finally {
                    bmp.recycle()
                }
            }
            ExportFormat.UHDR_JPEG -> {
                require(preset.oppoLook != null) { "Ultra HDR 需要 OPPO 大师风格" }
                val images = OppoEngine.renderUltraHdr(
                    rgb, raw.width, raw.height, neutralDisplay, oppoParams(preset, strength, adj),
                )
                try {
                    CaptureSaver.saveUltraHdr(
                        this, images.sdr, images.gainMap, opts.jpegQuality,
                        meta, preset, strength, suffix,
                    )
                } finally {
                    images.sdr.recycle()
                    if (images.gainMap !== images.sdr) images.gainMap.recycle()
                }
            }
            ExportFormat.HLG_PNG16 -> {
                require(preset.oppoLook != null || preset.x2dLook != null) {
                    "HLG 需要使用 OPPO 大师或哈苏 X2D 风格"
                }
                CaptureSaver.saveLossless16(
                    this, raw.width, raw.height, opts.format, meta, preset, strength, suffix,
                ) { sink ->
                    if (preset.oppoLook != null) {
                        OppoEngine.renderHlgRows16(
                            rgb, raw.width, raw.height, neutralDisplay,
                            oppoParams(preset, strength, adj), sink,
                        )
                    } else {
                        X2dEngine.load(this)
                        X2dEngine.renderHlgRows16(
                            rgb, raw.width, raw.height,
                            ColorEngine.adjustedSourceMatrix(neutralDisplay, adj),
                            preset.x2dLook!!, adj.oppoSceneCct, strength, sink,
                        )
                    }
                }
            }
            else -> CaptureSaver.saveLossless16(
                this, raw.width, raw.height, opts.format, meta, preset, strength, suffix,
            ) { sink ->
                if (preset.id == "none" || strength <= 0f) {
                    ColorEngine.renderNeutralRows16(rgb, raw.width, raw.height, neutralDisplay, adj, sink)
                } else {
                    ColorEngine.renderStyledRows16(
                        rgb, raw.width, raw.height, neutralDisplay, preset, strength, adj, sink,
                    )
                }
            }
        }
    }

    // ---------------- Batch export ----------------

    private fun startBatchExport(uris: List<Uri>) {
        if (!hasWritePermission()) {
            requestWritePermission { startBatchExport(uris) }
            return
        }
        val opts = exportOptions
        val preset = currentPreset
        val strength = currentStrength
        val adj = adjustments
        val bokeh = bokehSnapshot()
        if (opts.format == ExportFormat.UHDR_JPEG && preset.oppoLook == null) {
            toast("Ultra HDR 需要使用 OPPO 大师风格")
            return
        }
        if (opts.format == ExportFormat.HLG_PNG16 &&
            preset.oppoLook == null && preset.x2dLook == null
        ) {
            toast("HLG 需要使用 OPPO 大师或哈苏 X2D 风格")
            return
        }

        batchJob?.cancel()
        batchJob = ioScope.launch {
            var ok = 0
            var failed = 0
            for ((index, uri) in uris.withIndex()) {
                withContext(Dispatchers.Main) {
                    setLoading(true, "批量导出 ${index + 1}/${uris.size}…")
                }
                var cached: File? = null
                try {
                    val decoder = RawDecoder(this@MainActivity)
                    val file = decoder.importSaf(uri)
                    cached = file
                    val meta = runCatching {
                        DngMetadataReader(file).use { it.read() }
                    }.getOrNull()
                    val raw = try {
                        decoder.decode(file, halfSize = false, maxDim = opts.maxDim)
                    } finally {
                        decoder.close()
                    }
                    val dngMatrix = meta?.let { SourceCalibrator.buildNeutralDisplayMatrix(it) }
                    val dcpMatrix = if (dngMatrix == null) {
                        DcpProfiles.match(
                            this@MainActivity,
                            meta?.make ?: raw.make,
                            meta?.model ?: raw.model,
                        )?.matrix
                    } else null
                    val nd = dcpMatrix ?: raw.rgbCam ?: dngMatrix
                    val suffix = "_${index + 1}"
                    // Per-file scene CCT: each DNG in the batch may be shot warm/cool.
                    val fileAdj = adj.copy(
                        oppoSceneCct = meta?.let { SourceCalibrator.sceneCct(it) } ?: 5500f,
                        sceneBaselineEv = meta?.baselineExposure ?: 0f,
                    )

                    exportDecoded(raw, meta, nd, opts, preset, strength, fileAdj, bokeh, suffix)
                    ok++
                } catch (t: Throwable) {
                    Log.w(TAG, "Batch export failed for $uri", t)
                    failed++
                } finally {
                    cached?.let { runCatching { it.delete() } }
                }
            }
            withContext(Dispatchers.Main) {
                setLoading(false, null)
                toast(
                    if (failed == 0) "批量导出完成：成功 $ok 张"
                    else "批量导出完成：成功 $ok 张，失败 $failed 张",
                )
            }
        }
    }

    // ---------------- All-styles sheet (swipe up) ----------------

    /** Opens a 3/4-screen sheet showing every style as a larger live preview. */
    private fun showAllStyles() {
        if (sheetDialog?.isShowing == true) return
        // Source the full catalog: the main strip may be filtered to one brand.
        val looks = loadLookOrder()
        val dm = resources.displayMetrics
        val pad = (12 * dm.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E0E0E.toInt())
            setPadding(pad, (10 * dm.density).toInt(), pad, pad)
        }

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dm.density).toInt(), (4 * dm.density).toInt())
                .also { it.gravity = Gravity.CENTER_HORIZONTAL }
            setBackgroundColor(0xFF555555.toInt())
        })

        // Category filter header: tap to pick a brand/model, filtering the grid.
        val allLooks = looks.toList()
        val filterTitle = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_look_chip)
            val hp = (18 * dm.density).toInt()
            val vp = (11 * dm.density).toInt()
            setPadding(hp, vp, hp, vp)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (10 * dm.density).toInt()
                bottomMargin = (6 * dm.density).toInt()
            }
        }
        root.addView(filterTitle)

        val sheetRv = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            setBackgroundColor(0xFF0E0E0E.toInt())
        }
        val cellSize = ((dm.widthPixels - 2 * pad) / 3).coerceAtLeast(1)
        val sAdapter = SheetLookAdapter(
            looks.toMutableList(), thumbCache, sheetCells, cellSize,
            isSelected = { it.id == currentPreset.id },
            onClick = { look -> selectLook(look); sheetDialog?.dismiss() },
        )
        sheetAdapter = sAdapter
        sheetRv.adapter = sAdapter

        // Brand/model filter: tap the header to pick a category (with counts).
        val filterGroups = allLooks.filter { it.category != "关闭" }.groupBy { it.category }
        fun refreshFilter(cat: String?) {
            sheetCategory = cat
            val list = if (cat == null) allLooks else allLooks.filter { it.category == cat }
            sAdapter.looks.clear()
            sAdapter.looks.addAll(list)
            sAdapter.notifyDataSetChanged()
            // Remember the chosen brand/model filter across sheet opens and launches.
            prefs.edit().putString("sheet_category", cat ?: "").apply()
            // Mirror the choice on the main style strip.
            applyStripFilter(cat)
            filterTitle.text =
                if (cat == null) "全部风格 · ${allLooks.size} 种 ▾" else "$cat · ${list.size} 种 ▾"
        }
        filterTitle.setOnClickListener {
            val pm = android.widget.PopupMenu(this@MainActivity, filterTitle)
            pm.menu.add(0, 0, 0, "全部风格 (${allLooks.size})")
            filterGroups.entries.forEachIndexed { i, (cat, list) ->
                pm.menu.add(0, i + 1, i + 1, "$cat (${list.size})")
            }
            pm.setOnMenuItemClickListener { mi ->
                refreshFilter(if (mi.itemId == 0) null else filterGroups.keys.elementAt(mi.itemId - 1))
                true
            }
            pm.show()
        }
        // Restore the last-used filter, validated against the current catalog.
        val savedCat = prefs.getString("sheet_category", "").orEmpty()
        refreshFilter(if (savedCat.isNotBlank() && filterGroups.containsKey(savedCat)) savedCat else null)
        // Drag-to-reorder inside the sheet: short-hold to drag, reorders both
        // the grid and (on drop) the main strip; persists the new order.
        val sIth = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0,
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                if (sheetCategory != null) return false  // no reordering while filtered
                sAdapter.moveItem(vh.adapterPosition, target.adapterPosition)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun isLongPressDragEnabled(): Boolean = false
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                applySheetOrder()
            }
        })
        sIth.attachToRecyclerView(sheetRv)
        sheetRv.addOnItemTouchListener(ShortPressDragHelper(sheetRv, sIth))
        root.addView(sheetRv)

        val dlg = BottomSheetDialog(this)
        dlg.setContentView(root)
        dlg.setOnShowListener {
            val sheet = dlg.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?: return@setOnShowListener
            val h = (dm.heightPixels * 0.75f).toInt()
            sheet.layoutParams.height = h
            val beh = BottomSheetBehavior.from(sheet)
            beh.isFitToContents = false
            beh.peekHeight = h
            beh.skipCollapsed = true
            beh.state = BottomSheetBehavior.STATE_EXPANDED
        }
        dlg.setOnDismissListener {
            sheetCells.clear()
            sheetAdapter = null
            sheetCategory = null
            sheetDialog = null
        }
        sheetDialog = dlg
        dlg.show()
    }


    // ---------------- UI helpers ----------------

    private fun setLoading(loading: Boolean, message: String?) {
        binding.loadingGroup.visibility = if (loading) View.VISIBLE else View.GONE
        message?.let { binding.loadingText.text = it }
        binding.openButton.isEnabled = !loading
        binding.openBigButton.isEnabled = !loading
        binding.batchButton.isEnabled = !loading
        binding.saveButton.isEnabled = !loading && currentRaw != null
    }

    private fun updatePhotoInfo() {
        val meta = currentMetadata
        val raw = currentRaw
        binding.photoInfo.text = when {
            raw == null -> ""
            else -> {
                val make = meta?.make ?: raw.make
                val model = meta?.model ?: raw.model
                val cam = listOfNotNull(make, model).joinToString(" ").ifBlank { "RAW" }
                "$cam · ${raw.width}×${raw.height}\n色彩: $colorSourceLabel"
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        renderJob?.cancel()
        thumbJob?.cancel()
        batchJob?.cancel()
        ioScope.cancel()
        neutralBitmap?.recycle()
        styledBitmap?.let { if (it !== neutralBitmap) it.recycle() }
        neutralBitmap = null
        styledBitmap = null
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        previewBitmap = null
        currentDepth = null
        invalidateBokehCache()
        sheetDialog?.dismiss()
        sheetDialog = null
        exportDialog?.dismiss()
        exportDialog = null
        currentRawFile?.let { runCatching { it.delete() } }
        currentRawFile = null
    }
}

/**
 * Starts an ItemTouchHelper drag after a short hold (default 200 ms) instead
 * of the system ~500 ms long-press, so reordering feels responsive. Taps,
 * clicks and list scrolling still work: movement beyond the touch slop cancels
 * the pending drag, so a scroll or a flick never starts a reorder by accident.
 */
private class ShortPressDragHelper(
    private val rv: RecyclerView,
    private val ith: ItemTouchHelper,
    private val longPressMs: Long = 200L,
) : RecyclerView.OnItemTouchListener {
    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(rv.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var pending: Runnable? = null

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                rv.findChildViewUnder(e.x, e.y)?.let { child ->
                    val vh = rv.getChildViewHolder(child)
                    pending = Runnable { ith.startDrag(vh) }
                    handler.postDelayed(pending!!, longPressMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val p = pending ?: return false
                if (kotlin.math.abs(e.x - downX) > slop || kotlin.math.abs(e.y - downY) > slop) {
                    handler.removeCallbacks(p)
                    pending = null
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pending?.let { handler.removeCallbacks(it) }
                pending = null
            }
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit
    override fun onRequestDisallowInterceptTouchEvent(disallow: Boolean) {
        if (disallow) {
            pending?.let { handler.removeCallbacks(it) }
            pending = null
        }
    }
}
