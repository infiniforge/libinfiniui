package com.infinifolder.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.infinifolder.mime.MimeRegistry
import com.infinifolder.storage.DiagnosticLog
import com.infinifolder.theme.ThemeManager

/** Local file associations require an app-owned picker; Android's chooser has no local-default checkbox. */
class ExternalAppPickerActivity : Activity() {
    private data class Choice(val info: ResolveInfo?, val component: ComponentName, val action: String,
        val label: String, val internal: Intent? = null) {
    }
    private lateinit var target: Intent
    private lateinit var defaults: ExternalAppDefaults
    private var remember: CheckBox? = null
    private var scope: RadioGroup? = null
    private var dialog: AlertDialog? = null
    private var savedRemember = false
    private var savedScopeId: Int? = null
    private var showingAllApps = false
    private var launched = false
    private val sourceKey get() = intent.getStringExtra(ExternalAppChooser.SOURCE)
    private val fileName get() = intent.getStringExtra(ExternalAppChooser.NAME).orEmpty()
    private val extension get() = ExternalAppDefaults.extensionOf(fileName)
    private val genericBinaryTarget get() = MimeRegistry.isUnspecified(target.type)
    private val selectingEditor get() = intent.getBooleanExtra(ExternalAppChooser.SELECT_EDITOR, false)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    /** Keep the Infini app family together at the top of both app lists. */
    private fun appOrder(): Comparator<Choice> = compareBy<Choice> {
        val packageName = it.component.packageName.substringAfterLast('.').startsWith("infini", ignoreCase = true)
        val appName = it.label.startsWith("Infini", ignoreCase = true)
        if (packageName || appName) 0 else 1
    }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }

    override fun onCreate(state: Bundle?) {
        setTheme(com.infinifolder.viewer.common.R.style.ExternalEditHandoffTheme)
        super.onCreate(state)
        if (state?.getBoolean("launched", false) == true ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) { finish(); return }
        ThemeManager.init(applicationContext)
        @Suppress("DEPRECATION")
        val requested = intent.getParcelableExtra<Intent>(ExternalAppChooser.TARGET)
        if (requested == null || requested.action !in setOf(
                Intent.ACTION_VIEW, Intent.ACTION_EDIT, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            finish(); return
        }
        target = requested
        defaults = ExternalAppDefaults(this)
        savedRemember = state?.getBoolean("remember") ?: false
        savedScopeId = state?.getInt("scope_id") ?: if (state?.getBoolean("file_scope") == true) SCOPE_FILE else null
        // A restored picker may show choices, but must not repeat its old target automatically.
        loadChoices(useDefault = state == null &&
            !intent.getBooleanExtra(ExternalAppChooser.FORCE_CHOOSER, false) && !selectingEditor)
    }
    private fun choices(): List<Choice> {
        val actions = when (target.action) {
            Intent.ACTION_EDIT -> listOf(Intent.ACTION_EDIT, Intent.ACTION_VIEW)
            Intent.ACTION_VIEW -> listOf(Intent.ACTION_VIEW)
            Intent.ACTION_SEND -> listOf(Intent.ACTION_SEND)
            Intent.ACTION_SEND_MULTIPLE -> listOf(Intent.ACTION_SEND_MULTIPLE)
            else -> emptyList()
        }
        val external = actions.flatMap { action ->
            val query = Intent(target).setAction(action).setComponent(null).setPackage(null)
            if (intent.getBooleanExtra(ExternalAppChooser.STAGE_EXTERNAL, false)) {
                // External receivers will get a grantable working-copy content URI,
                // including for archive/network sources. This URI is for matching only.
                query.setDataAndType(android.net.Uri.parse("content://$packageName.external-edit/choice/${android.net.Uri.encode(fileName)}"), target.type)
            }
            if (selectingEditor && action == Intent.ACTION_VIEW) query.setDataAndType(target.data, "text/plain")
            packageManager.queryIntentActivities(query, PackageManager.MATCH_DEFAULT_ONLY)
                .filter { it.activityInfo.packageName != packageName && it.activityInfo.exported &&
                    it.activityInfo.enabled && it.activityInfo.applicationInfo.enabled }
                .map { Choice(it, ComponentName(it.activityInfo.packageName, it.activityInfo.name), action,
                    it.loadLabel(packageManager).toString()) }
        }.distinctBy { it.component }.sortedWith(appOrder())
        @Suppress("DEPRECATION")
        val internal = intent.getParcelableExtra<Intent>(ExternalAppChooser.INTERNAL_TARGET)
            ?.takeIf { candidate -> !selectingEditor && target.action == Intent.ACTION_VIEW &&
                candidate.component?.packageName == packageName && candidate.data == target.data &&
                ViewerComponents.registry.query(io.github.gretchycat.infinistream.Operations.VIEW).any {
                    it.handler.service(ViewerComponent::class.java)?.activityClassName == candidate.component?.className
                } }
        return listOfNotNull(internal?.let { Choice(null, it.component!!, Intent.ACTION_VIEW, "Open internally", it) }) + external
    }
    private fun allApps(): List<Choice> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(query, 0)
            .asSequence()
            .filter { it.activityInfo.packageName != packageName && it.activityInfo.exported &&
                it.activityInfo.enabled && it.activityInfo.applicationInfo.enabled }
            .distinctBy { it.activityInfo.packageName }
            .map { Choice(it, ComponentName(it.activityInfo.packageName, it.activityInfo.name),
                target.action ?: Intent.ACTION_VIEW, it.loadLabel(packageManager).toString()) }
            .sortedWith(appOrder())
            .toList()
    }
    private fun loadChoices(useDefault: Boolean) {
        Thread({
            try {
                val compatible = choices()
                val preferredComponent = if (useDefault) defaults.candidates(target.action!!, sourceKey, target.type, fileName)
                    .firstOrNull() else null
                // Local defaults are explicit app choices. A handler may intentionally
                // accept files by extension even when Android's MIME-filter query omits it.
                val preferred = preferredComponent?.let { component ->
                    compatible.firstOrNull { it.component == component }
                        ?: if (SavedDefaultLaunchPolicy.includeExplicit(
                                component.flattenToString(), compatible.map { it.component.flattenToString() }.toSet(),
                                defaults.isAvailable(component))) explicitChoice(component) else null
                }
                val available = if (preferred != null && compatible.none { it.component == preferred.component })
                    compatible + preferred else compatible
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (preferred != null) launch(preferred, available, rememberChoice = false)
                    else if (useDefault && genericBinaryTarget && extension != null && available.none { it.internal == null }) {
                        available.firstOrNull { it.internal != null }?.let { launch(it, available, rememberChoice = false) }
                            ?: showChoices(available)
                    }
                    else showChoices(available)
                }
            } catch (error: Exception) {
                DiagnosticLog.record("external-app.query-failed", error = error)
                runOnUiThread { if (!isFinishing && !isDestroyed) showChoices(emptyList(), "Could not list installed apps. Close this picker and try again.") }
            }
        }, "ExternalAppChoices").start()
    }

    private fun explicitChoice(component: ComponentName): Choice {
        val activity = packageManager.getActivityInfo(component, 0)
        val label = runCatching { activity.loadLabel(packageManager).toString() }
            .getOrDefault(component.packageName)
        return Choice(null, component, target.action ?: Intent.ACTION_VIEW, label)
    }
    private fun showChoices(available: List<Choice>, failure: String? = null) {
        dialog?.dismiss()
        val builder = CacheDialogs.builder(this)
        val colors = ThemeManager.activeTheme
        val body = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        body.addView(TextView(builder.context).apply {
            text = failure ?: if (showingAllApps) "All installed apps. Some apps may not be able to open this file."
                else if (available.isEmpty()) "No other installed app can handle this file."
                else if (selectingEditor) "Used by Edit externally. Incompatible file types will still ask."
                else "File type: ${MimeRegistry.normalize(target.type)}"
            setTextColor(colors.textSecondary); setPadding(0, dp(4), 0, dp(8))
        })
        if (available.isNotEmpty()) {
            body.addView(ListView(builder.context).apply {
                adapter = object : BaseAdapter() {
                    override fun getCount() = available.size
                    override fun getItem(position: Int) = available[position]
                    override fun getItemId(position: Int) = position.toLong()
                    override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                        val choice = available[position]
                        return LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(8), 0, dp(8))
                            addView(ImageView(context).apply {
                                setImageDrawable(choice.info?.loadIcon(packageManager) ?: applicationInfo.loadIcon(packageManager)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            }, LinearLayout.LayoutParams(dp(40), dp(40)))
                            addView(LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0)
                                addView(TextView(context).apply { text = choice.label; textSize = 16f; setTextColor(colors.textPrimary) })
                                addView(TextView(context).apply { text = if (choice.internal != null) "Built-in viewer" else choice.component.packageName; textSize = 12f; setTextColor(colors.textSecondary) })
                            }, LinearLayout.LayoutParams(0, -2, 1f))
                        }
                    }
                }
                setOnItemClickListener { _, _, position, _ -> launch(available[position], available, remember?.isChecked == true) }
            }, LinearLayout.LayoutParams(-1, minOf(dp(300), resources.displayMetrics.heightPixels / 3)))
        }
        val canRemember = target.action in setOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT)
        if (!selectingEditor && canRemember) {
            remember = CheckBox(builder.context).apply {
                text = "Remember in InfiniFolder"; isChecked = savedRemember; setTextColor(colors.textPrimary)
            }
            scope = RadioGroup(builder.context).apply {
                orientation = RadioGroup.VERTICAL
                addView(RadioButton(context).apply {
                    id = SCOPE_FILE; text = "This file only"; isEnabled = sourceKey != null
                    setTextColor(colors.textPrimary)
                })
                val extensionScope = genericBinaryTarget && extension != null
                if (extensionScope) addView(RadioButton(context).apply {
                    id = SCOPE_EXTENSION; text = "All .$extension files"; setTextColor(colors.textPrimary)
                }) else addView(RadioButton(context).apply {
                    id = SCOPE_TYPE; text = "All files of this type"; setTextColor(colors.textPrimary)
                })
                check(savedScopeId?.takeIf { id -> (0 until childCount).any { getChildAt(it).id == id } }
                    ?: if (extensionScope) SCOPE_EXTENSION else SCOPE_TYPE)
                visibility = if (savedRemember) View.VISIBLE else View.GONE
            }
            remember!!.setOnCheckedChangeListener { _, checked -> scope?.visibility = if (checked) View.VISIBLE else View.GONE }
            body.addView(remember); body.addView(scope)
        }
        val title = intent.getCharSequenceExtra(ExternalAppChooser.TITLE) ?: "Open with…"
        val allAppsButton = if (!selectingEditor) Button(builder.context).apply {
            text = if (showingAllApps) "Show compatible apps" else "All apps…"
            setOnClickListener {
                savedRemember = remember?.isChecked ?: savedRemember
                savedScopeId = scope?.checkedRadioButtonId
                if (showingAllApps) {
                    showingAllApps = false
                    showChoices(choices())
                } else {
                    Thread({
                        val result = runCatching { allApps() }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            showingAllApps = true
                            showChoices(result.getOrDefault(emptyList()), if (result.isFailure)
                                "Could not list installed apps. Close this picker and try again." else null)
                        }
                    }, "ExternalAllApps").start()
                }
            }
        } else null
        if (allAppsButton != null) body.addView(allAppsButton)
        dialog = builder.setTitle(if (showingAllApps) "$title — All apps" else title)
            .setView(ScrollView(builder.context).apply { addView(body) })
            .setNegativeButton("Cancel") { _, _ -> finish() }.setOnCancelListener { finish() }
            .create().also { it.show(); CacheDialogs.style(it) }
    }
    private fun launch(choice: Choice, available: List<Choice>, rememberChoice: Boolean) {
        if (choice.component.packageName == packageName && choice.internal == null) return
        if (selectingEditor) {
            defaults.editor = choice.component
            setResult(RESULT_OK); finish(); return
        }
        try {
            // The original data, MIME, flags and ClipData grants survive explicit selection.
            val launch = choice.internal?.let(::Intent) ?: if (intent.getBooleanExtra(ExternalAppChooser.STAGE_EXTERNAL, false)) {
                Intent(this, ExternalEditActivity::class.java).setData(target.data)
                    .putExtra("displayName", fileName)
                    .putExtra(ExternalAppChooser.EXTERNAL_COMPONENT, choice.component.flattenToString())
                    .putExtra(ExternalAppChooser.EXTERNAL_ACTION, choice.action)
            } else Intent(target).setAction(choice.action).setComponent(choice.component).setPackage(null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            if (rememberChoice && target.action in setOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT)) defaults.remember(target.action!!,
                when (scope?.checkedRadioButtonId) {
                    SCOPE_FILE -> ExternalAppDefaults.FILE
                    SCOPE_EXTENSION -> ExternalAppDefaults.EXTENSION
                    else -> ExternalAppDefaults.TYPE
                },
                sourceKey, target.type, fileName, choice.component)
            launched = true
            intent.removeExtra(ExternalAppChooser.TARGET)
            DiagnosticLog.record("external-app.launched", "action=${choice.action} remembered=$rememberChoice")
            finish()
        } catch (error: Exception) {
            DiagnosticLog.record("external-app.launch-failed", error = error)
            showChoices(available, "That app could not open this file. Choose another app.")
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("remember", remember?.isChecked ?: savedRemember)
        outState.putInt("scope_id", scope?.checkedRadioButtonId ?: savedScopeId ?: SCOPE_TYPE)
        outState.putBoolean("file_scope", scope?.checkedRadioButtonId == SCOPE_FILE)
        outState.putBoolean("launched", launched)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { dialog?.dismiss(); super.onDestroy() }

    private companion object {
        const val SCOPE_FILE = 1
        const val SCOPE_EXTENSION = 2
        const val SCOPE_TYPE = 3
    }
}
