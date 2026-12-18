package com.freetv.app

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.commit
import androidx.fragment.app.commitNow
import androidx.lifecycle.lifecycleScope
import com.freetv.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Host activity. Since Phase 21 it owns the custom nav bar (view_nav.xml: Home, Browse, My List, Settings):
 * bottom on phones; tablets and TV use the sidebar. Each tab fragment is added once (first visit) with a tag and then only
 * shown / hidden, so its state is kept and switching is instant. BACK from a non-Home tab returns to Home.
 * Since Phase 24 a category grid ("See all", openBrowse(group)) can sit on the back stack above the current tab.
 *
 * Phase 43: on tablets (smallest width 600dp or more) and on TV the bottom bar is replaced by a sidebar on the left
 * (view_sidebar.xml): Home, All channels, My List, Settings. Wide tablets (width 840dp or more) show it with labels, the categories of the
 * loaded channels; narrower tablets show a slim icon rail. The tabs, fragments and back handling are unchanged:
 * `items` simply points at the sidebar entries instead of the bottom bar entries.
 */
class MainActivity : AppCompatActivity() {

    private class NavItem(val root: View, val icon: ImageView, val label: TextView)

    private lateinit var b: ActivityMainBinding
    private lateinit var items: List<NavItem>
    private var current = -1

    private val vm: MainViewModel by viewModels()

    /** Phase 43: true on tablets and TV: the nav is the sidebar on the left. Fragments read it in onViewCreated. */
    var usesSidebar = false
        private set

    /** Phase 43: true when the sidebar is the wide one (labels, categories); false = slim icon rail or no sidebar. */
    var sidebarExpanded = false
        private set

    /** Phase 43: width the sidebar takes from the screen, in px (0 without sidebar). Grids use it to count their columns. */
    val sidebarWidthPx: Int
        get() = if (usesSidebar) resources.getDimensionPixelSize(R.dimen.side_w) else 0

    // Phase 43: sidebar categories (names of the first rows of Home, see RowBuilder), their views, and the one whose grid is open now
    private var categoryJob: Job? = null
    private var categoryNames: List<String> = emptyList()
    private val categoryViews = LinkedHashMap<String, TextView>()
    private var activeCategory: String? = null

    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            selectTab(TAB_HOME)
            items[TAB_HOME].root.requestFocus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen() // must stay BEFORE super.onCreate (swaps Theme.Wosux.Starting for Theme.FreeTV)
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        CrashLog.showIfAny(this)
        if (savedInstanceState == null) showSplash()

        val tv = isTv()
        usesSidebar = tv || resources.getBoolean(R.bool.sidebar_capable) // TV uses the tablet layout too
        sidebarExpanded = usesSidebar && resources.getBoolean(R.bool.sidebar_expanded)

        val n = b.nav
        items = if (usesSidebar) {
            val sb = b.side
            listOf(
                NavItem(sb.sideHome, sb.sideHomeIcon, sb.sideHomeLabel),
                NavItem(sb.sideBrowse, sb.sideBrowseIcon, sb.sideBrowseLabel),
                NavItem(sb.sideList, sb.sideListIcon, sb.sideListLabel),
                NavItem(sb.sideSettings, sb.sideSettingsIcon, sb.sideSettingsLabel)
            )
        } else {
            listOf(
                NavItem(n.navHome, n.navHomeIcon, n.navHomeLabel),
                NavItem(n.navBrowse, n.navBrowseIcon, n.navBrowseLabel),
                NavItem(n.navList, n.navListIcon, n.navListLabel),
                NavItem(n.navSettings, n.navSettingsIcon, n.navSettingsLabel)
            )
        }

        if (usesSidebar) {
            // Tablet: the sidebar replaces the bottom bar
            n.root.visibility = View.GONE
            setupSidebar()
        }

        for (i in items.indices) {
            items[i].root.setOnClickListener { selectTab(i) }
        }
        onBackPressedDispatcher.addCallback(this, backToHome)
        // Phase 43: when the category grid is closed (BACK or its back button), the sidebar entry of the tab is lit again
        supportFragmentManager.addOnBackStackChangedListener {
            if (supportFragmentManager.backStackEntryCount == 0 && activeCategory != null) setActiveCategory(null)
        }

        // First start: Home. After rotation the FragmentManager has already restored the fragments (with their hidden state);
        // selectTab only makes sure the saved tab is the visible one.
        val startTab = savedInstanceState?.getInt(KEY_TAB, TAB_HOME) ?: TAB_HOME
        if (savedInstanceState != null && supportFragmentManager.backStackEntryCount > 0) {
            // A category grid (openBrowse(group)) was open: it is restored on top of the hidden tab.
            // Only sync the nav state; selectTab would show the tab again underneath the grid.
            current = startTab
            backToHome.isEnabled = startTab != TAB_HOME
            activeCategory = if (usesSidebar) savedInstanceState.getString(KEY_CATEGORY) else null
            updateNav()
        } else {
            selectTab(startTab)
        }
    }

    /**
     * Wosux Stream splash: full-screen overlay (glow swooshes, W logo, wordmark, loading bar) shown over the app
     * for a moment on a fresh start, then faded out. The system splash (Theme.Wosux.Starting) is the same black
     * with the W logo, so the hand-over to this screen is seamless. The app keeps loading underneath.
     */
    private var splashView: View? = null
    private val splashHandler = Handler(Looper.getMainLooper())

    private fun showSplash() {
        val v = LayoutInflater.from(this).inflate(R.layout.view_splash, null)
        addContentView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        splashView = v
        val fill = v.findViewById<View>(R.id.splashFill)
        fill.pivotX = 0f
        fill.scaleX = 0f
        fill.animate().scaleX(1f).setDuration(SPLASH_BAR_MS).setInterpolator(DecelerateInterpolator()).start()
        splashHandler.postDelayed({
            v.animate().alpha(0f).setDuration(350).withEndAction {
                (v.parent as? ViewGroup)?.removeView(v)
                if (splashView === v) splashView = null
            }.start()
        }, SPLASH_HOLD_MS)
    }

    override fun onDestroy() {
        splashHandler.removeCallbacksAndMessages(null)
        splashView?.animate()?.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, current)
        activeCategory?.let { outState.putString(KEY_CATEGORY, it) }
    }

    /** Used by the "All channels" button on Home: switch to the Browse tab (no back stack, no replace). */
    fun openBrowse() {
        selectTab(TAB_BROWSE)
        items[TAB_BROWSE].root.requestFocus()
    }

    /**
     * "See all >" on a Home row (Phase 24): pushes BrowseFragment.newInstance(group) onto the back stack, above the current tab.
     * The tab below is hidden (not replaced), so BACK shows it again exactly as it was (scroll position, focus state).
     * BACK or the grid's back button pops it; a click on a nav item drops it first (see selectTab).
     */
    fun openBrowse(group: String?) {
        val fm = supportFragmentManager
        if (fm.isStateSaved || fm.backStackEntryCount > 0) return
        val below = if (current in TAGS.indices) fm.findFragmentByTag(TAGS[current]) else null
        fm.commit {
            setReorderingAllowed(true)
            if (below != null) hide(below)
            add(R.id.container, BrowseFragment.newInstance(group), TAG_GROUP)
            addToBackStack(TAG_GROUP)
        }
        setActiveCategory(group) // Phase 43: the sidebar entry of this category is lit while its grid is open
    }

    // Phase 43: a category of the sidebar was clicked: close the grid that may be open, then open this one
    private fun openCategory(name: String) {
        val fm = supportFragmentManager
        if (fm.isStateSaved) return
        if (fm.backStackEntryCount > 0) fm.popBackStackImmediate(TAG_GROUP, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        openBrowse(name)
    }

    private fun isTv(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)

    private fun selectTab(tab: Int) {
        if (tab !in TAGS.indices) return
        if (activeCategory != null) setActiveCategory(null)
        val fm = supportFragmentManager
        // A category grid on top of the tab must go first, otherwise it would stay on screen over the tab that is selected now
        if (fm.backStackEntryCount > 0) fm.popBackStackImmediate(TAG_GROUP, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        val target = fm.findFragmentByTag(TAGS[tab])
        if (tab == current && target != null && !target.isHidden) return

        fm.commitNow {
            for (i in TAGS.indices) {
                if (i != tab) {
                    val other = fm.findFragmentByTag(TAGS[i])
                    if (other != null) hide(other)
                }
            }
            if (target == null) add(R.id.container, newTab(tab), TAGS[tab]) else show(target)
        }
        current = tab
        backToHome.isEnabled = tab != TAB_HOME
        updateNav()
    }

    private fun newTab(tab: Int): Fragment = when (tab) {
        TAB_HOME -> HomeFragment()
        TAB_BROWSE -> BrowseFragment()
        TAB_LIST -> MyListFragment()
        else -> SettingsFragment() // Settings (Phase 31)
    }

    private fun updateNav() {
        val accent = ContextCompat.getColor(this, if (usesSidebar) R.color.text else R.color.accent)
        val dim = ContextCompat.getColor(this, if (usesSidebar) R.color.side_text else R.color.text_dim)
        val categoryOpen = activeCategory != null // the sidebar lights the category instead of the tab
        for (i in items.indices) {
            val item = items[i]
            val on = i == current && !categoryOpen
            val color = if (on) accent else dim
            item.icon.setColorFilter(color)
            item.label.setTextColor(color)
            item.root.isSelected = on
        }
    }

    // ---- Phase 43: tablet sidebar ----

    // Shows the sidebar and sets it up for its mode: wide tablet = labels + categories, narrower tablet = slim icon rail
    private fun setupSidebar() {
        val sb = b.side
        sb.root.visibility = View.VISIBLE
        sb.sidePakistan.setOnClickListener { openCategory(SIDE_PAKISTAN) }
        sb.sideSports.setOnClickListener { openCategory(HomeMix.SPORTS) }
        applyCategoryState()
        val expanded = sidebarExpanded
        val rows = listOf<LinearLayout>(sb.sideHome, sb.sidePakistan, sb.sideSports, sb.sideBrowse, sb.sideList, sb.sideSettings)
        if (!expanded) {
            // Rail: icons only, centered
            for (r in rows) {
                r.gravity = Gravity.CENTER
                r.setPadding(0, 0, 0, 0)
            }
            for (item in items) item.label.visibility = View.GONE
            sb.sidePakistanLabel.visibility = View.GONE
            sb.sideSportsLabel.visibility = View.GONE
            sb.sideWordmark.visibility = View.GONE
            sb.sideBrand.gravity = Gravity.CENTER
            sb.sideBrand.setPadding(0, sb.sideBrand.paddingTop, 0, sb.sideBrand.paddingBottom)
            return
        }
        // Wide sidebar: the full "W Stream" logo (side_wordmark) replaces the small icon
        sb.sideLogo.visibility = View.GONE
        sb.sideCricket.visibility = View.VISIBLE
        // The categories follow what Home shows (Sports + Pakistani categories on the start source)
        vm.channels.observe(this) { refreshCategories() }
        vm.source.observe(this) { refreshCategories() }
    }

    // Builds the list of category names on a background thread (same rows as Home), then updates the sidebar if it changed
    private fun refreshCategories() {
        if (!sidebarExpanded) return
        val all = vm.channels.value.orEmpty()
        val homeMix = vm.source.value?.url == Sources.HOME.url
        categoryJob?.cancel()
        categoryJob = lifecycleScope.launch {
            val names = withContext(Dispatchers.Default) {
                RowBuilder.build(all, emptyList(), emptyList(), false, homeMix)
                    .filter { it.id.startsWith(GROUP_ID_PREFIX) }
                    .filter { it.id != GROUP_ID_PREFIX + HomeMix.SPORTS } // fixed entry above
                    .take(SIDE_CATEGORIES)
                    .map { it.id.substring(GROUP_ID_PREFIX.length) }
            }
            if (names != categoryNames) {
                categoryNames = names
                rebuildCategoryViews()
            }
        }
    }

    private fun rebuildCategoryViews() {
        val box = b.side.sideCategories
        box.removeAllViews()
        categoryViews.clear()
        b.side.sideCatTitle.visibility = if (categoryNames.isEmpty()) View.GONE else View.VISIBLE
        val dp = resources.displayMetrics.density
        for (name in categoryNames) {
            val row = TextView(this)
            row.text = name
            row.textSize = 14f
            row.maxLines = 1
            row.ellipsize = TextUtils.TruncateAt.END
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding((14 * dp).toInt(), 0, (10 * dp).toInt(), 0)
            row.background = ContextCompat.getDrawable(this, R.drawable.bg_side_item)
            row.isClickable = true
            row.isFocusable = true
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (40 * dp).toInt())
            lp.topMargin = (2 * dp).toInt()
            row.layoutParams = lp
            row.setOnClickListener { openCategory(name) }
            box.addView(row)
            categoryViews[name] = row
        }
        applyCategoryState()
    }

    // Lights the sidebar entry of the open category (if any), the others are dim
    private fun applyCategoryState() {
        val accent = ContextCompat.getColor(this, if (usesSidebar) R.color.text else R.color.accent)
        val dim = ContextCompat.getColor(this, if (usesSidebar) R.color.side_text else R.color.text_dim)
        val fixed = listOf(
            Triple(SIDE_PAKISTAN, b.side.sidePakistan, b.side.sidePakistanIcon to b.side.sidePakistanLabel),
            Triple(HomeMix.SPORTS, b.side.sideSports, b.side.sideSportsIcon to b.side.sideSportsLabel)
        )
        for ((name, row, views) in fixed) {
            val on = name == activeCategory
            row.isSelected = on
            views.first.setColorFilter(if (on) accent else dim)
            views.second.setTextColor(if (on) accent else dim)
        }
        for ((name, row) in categoryViews) {
            val on = name == activeCategory
            row.isSelected = on
            row.setTextColor(if (on) accent else dim)
        }
    }

    // A category grid opened (name) or closed (null). Only the wide sidebar shows categories, so nothing changes without it.
    private fun setActiveCategory(name: String?) {
        if (!usesSidebar) return
        if (name == activeCategory) return
        activeCategory = name
        applyCategoryState()
        if (current >= 0) updateNav()
    }

    private companion object {
        const val SIDE_PAKISTAN = "Pakistan"
        const val TAB_HOME = 0
        const val TAB_BROWSE = 1
        const val TAB_LIST = 2
        const val KEY_TAB = "tab"
        const val KEY_CATEGORY = "category"
        const val GROUP_ID_PREFIX = "group:"  // id of a category row (RowBuilder)
        const val SIDE_CATEGORIES = 10        // categories listed in the wide sidebar
        const val SPLASH_HOLD_MS = 2000L // how long the splash stays before fading out
        const val SPLASH_BAR_MS = 1900L  // loading bar fill time
        const val TAG_GROUP = "group_browse" // fragment tag AND back stack name of the category grid
        val TAGS = arrayOf("tab_home", "tab_browse", "tab_list", "tab_settings")
    }
}
