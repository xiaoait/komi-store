package zed.rainxch.core.presentation.components.bars

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.model.appearance.DockGlassStyle
import zed.rainxch.core.presentation.components.badge.KomiBadge
import zed.rainxch.core.presentation.components.badge.KomiBadgeSize
import zed.rainxch.core.presentation.components.badge.KomiBadgedBox
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalAnimatedVisibilityScope
import zed.rainxch.core.presentation.locals.LocalDockGlass
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.locals.LocalSharedTransitionScope
import zed.rainxch.core.presentation.personality.ClassicPersonality
import zed.rainxch.core.presentation.spacing.Spacing
import zed.rainxch.core.presentation.testing.KomiTestTags
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.search_repositories_hint
import zed.rainxch.githubstore.core.presentation.res.show_tabs
import kotlin.math.roundToInt

// Classic's tab card, after Chocola: one card at the bottom of the tab screens with the screen's
// search field and actions, and the tab row under them. The row folds behind a toggle while the
// content scrolls down and unfolds on the way up. The app shell owns the tabs and the fold, shared
// by every tab, and gives each tab destination a LocalTabCardSlot. KomiScaffold draws the card in
// the screen's own composition, after its top bar hands over the search field and actions, so the
// field never recomposes with a value its screen has already replaced (that loses typing). A
// shared element keeps the card in place while the tabs slide.
@Stable
class KomiTabCardState {
    internal var folded by mutableStateOf(false)
    internal var items by mutableStateOf<ImmutableList<KomiNavItem>>(persistentListOf())
    internal var onSelect: (String) -> Unit = {}
    internal var onSearch: () -> Unit = {}

    // The liquid slider lives in the shared state, not in each tab screen's own
    // card, so its pill animates from the old tab to the new one across a switch
    // instead of resetting per screen and appearing stuck.
    internal val sliderPosition = Animatable(0f)
    internal var sliderTarget by mutableStateOf<Int?>(null)
    internal var sliderInitialized = false
    private val parts = HashMap<String, TabCardParts>()

    internal val foldConnection =
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (consumed.y < 0f) {
                    folded = true
                } else if (consumed.y > 0f) {
                    folded = false
                }
                return Offset.Zero
            }
        }

    fun slot(tabId: String): KomiTabCardSlot = KomiTabCardSlot(this, tabId)

    // The app shell's part: the tabs, what picking one does and what the search field opens.
    fun setTabs(
        items: ImmutableList<KomiNavItem>,
        onSelect: (String) -> Unit,
        onSearch: () -> Unit,
    ) {
        this.items = items
        this.onSelect = onSelect
        this.onSearch = onSearch
    }

    internal fun parts(tabId: String): TabCardParts = parts.getOrPut(tabId) { TabCardParts() }
}

// A tab destination's slot: the shared state and the tab the screen belongs to, which its card
// shows as selected.
@Immutable
data class KomiTabCardSlot(
    val state: KomiTabCardState,
    val tabId: String,
)

val LocalTabCardSlot = staticCompositionLocalOf<KomiTabCardSlot?> { null }

// What a tab screen's top bar hands its card, written while composing, ahead of the card that
// reads it further down the same composition.
@Stable
internal class TabCardParts {
    var search by mutableStateOf<(@Composable () -> Unit)?>(null)
    var actions by mutableStateOf<(@Composable RowScope.() -> Unit)?>(null)
}

@Composable
internal fun HandToTabCard(
    slot: KomiTabCardSlot,
    search: (@Composable () -> Unit)?,
    actions: (@Composable RowScope.() -> Unit)?,
) {
    val parts = slot.state.parts(slot.tabId)
    parts.search = search
    parts.actions = actions
}

// A tab screen's scaffold runs its top bar here, ahead of the card, instead of in Material's top
// bar slot, which is composed during layout, after the card.
@Composable
internal fun HandTopBarToTabCard(
    slot: KomiTabCardSlot?,
    topBar: (@Composable () -> Unit)?,
) {
    if (slot != null) topBar?.invoke()
}

internal fun Modifier.foldsTabCard(slot: KomiTabCardSlot?): Modifier = if (slot == null) this else nestedScroll(slot.state.foldConnection)

// The room a tab screen's list leaves at its end for the folded card. The list scrolls under the
// card (see withoutBottom); the unfolded tab row covers a little more of it.
@Composable
internal fun tabCardContentInsets(slot: KomiTabCardSlot?): WindowInsets {
    if (slot == null) return ScaffoldDefaults.contentWindowInsets
    val extra =
        when (LocalDockGlass.current.style) {
            DockGlassStyle.OFF -> 0.dp
            DockGlassStyle.FULL_WIDTH -> 8.dp
            else -> 20.dp
        }
    return ScaffoldDefaults.contentWindowInsets.add(WindowInsets(bottom = FoldedHeight + extra))
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun KomiTabCard(
    slot: KomiTabCardSlot?,
    fab: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    backdrop: DockBackdrop? = null,
) {
    if (slot == null) return
    ResizeWindowForKeyboard()
    val state = slot.state
    val parts = state.parts(slot.tabId)
    val search = parts.search
    val actions = parts.actions
    val motion = LocalPersonality.current.motion
    val haptics = LocalHapticFeedback.current
    // While the keyboard is up the card keeps only the field and the actions.
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val typing by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val glass = LocalDockGlass.current
    val fullWidth = glass.style == DockGlassStyle.FULL_WIDTH
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .then(if (fullWidth) Modifier else Modifier.navigationBarsPadding())
                .imePadding()
                .padding(
                    horizontal = if (fullWidth) 0.dp else Spacing.md,
                    vertical = if (fullWidth) 0.dp else Spacing.sm,
                ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        // The screen's FAB rides above the card's end, like Chocola's shuffle button.
        if (!typing) {
            fab?.let {
                Box(
                    modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    CompositionLocalProvider(LocalInBar provides true, content = it)
                }
            }
        }
        CardSurface(
            backdrop = backdrop,
            modifier =
                tabSwitchModifier()
                    .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier.widthIn(max = 560.dp))
                    .testTag(KomiTestTags.CLASSIC_TAB_CARD),
        ) {
            Column(
                modifier =
                    Modifier
                        .animateContentSize(motion.bouncySpatial())
                        .then(if (fullWidth) Modifier.navigationBarsPadding() else Modifier),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = SearchRowHeight).padding(horizontal = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    AnimatedVisibility(
                        visible = state.folded && !typing,
                        enter = scaleIn(motion.bouncySpatial()) + fadeIn(motion.fastEffects()),
                        exit = scaleOut(motion.fastEffects()) + fadeOut(motion.fastEffects()),
                    ) {
                        TabToggle(
                            item = state.items.firstOrNull { it.id == slot.tabId },
                            anyBadge = state.items.any { it.badgeCount > 0 },
                            onClick = { state.folded = false },
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        if (search != null) search() else SearchPill(onClick = { state.onSearch() })
                    }
                    actions?.let { content ->
                        CompositionLocalProvider(LocalInBar provides true) {
                            Row(verticalAlignment = Alignment.CenterVertically, content = content)
                        }
                    }
                }
                AnimatedVisibility(
                    visible = !state.folded && !typing,
                    enter = expandVertically(motion.bouncySpatial()) + fadeIn(motion.fastEffects()),
                    exit = shrinkVertically(motion.fastEffects()) + fadeOut(motion.fastEffects()),
                ) {
                    if (glass.style == DockGlassStyle.SLIDER) {
                        LiquidSliderNavRow(
                            state = state,
                            items = state.items,
                            selectedId = slot.tabId,
                            onSelect = { id ->
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                state.onSelect(id)
                            },
                        )
                    } else {
                        // The other styles keep tap selection and gain the same
                        // sideways drag: swipe the row to move one tab over.
                        val selectedIndex = state.items.indexOfFirst { it.id == slot.tabId }
                        val dragTotal = remember { floatArrayOf(0f) }
                        Box(
                            modifier =
                                Modifier.pointerInput(state.items, selectedIndex) {
                                    detectHorizontalDragGestures(
                                        onDragStart = { dragTotal[0] = 0f },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            dragTotal[0] += dragAmount
                                        },
                                        onDragEnd = {
                                            val threshold = 56.dp.toPx()
                                            val next =
                                                when {
                                                    dragTotal[0] > threshold -> selectedIndex + 1
                                                    dragTotal[0] < -threshold -> selectedIndex - 1
                                                    else -> selectedIndex
                                                }.coerceIn(0, (state.items.size - 1).coerceAtLeast(0))
                                            if (next != selectedIndex && state.items.isNotEmpty()) {
                                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                                state.sliderTarget = next
                                                state.onSelect(state.items[next].id)
                                            }
                                        },
                                    )
                                },
                        ) {
                            ClassicNavRow(
                                items = state.items,
                                selectedId = slot.tabId,
                                onSelect = { id ->
                                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                    state.sliderTarget = state.items.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                                    state.onSelect(id)
                                },
                                containerColor = Color.Transparent,
                                windowInsets = WindowInsets(0, 0, 0, 0),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CardSurface(
    modifier: Modifier = Modifier,
    backdrop: DockBackdrop? = null,
    content: @Composable () -> Unit,
) {
    val glass = LocalDockGlass.current
    if (glass.style == DockGlassStyle.OFF) {
        Surface(
            shape = RoundedCornerShape(CardCorner),
            color = LocalPersonality.current.colors.surfaceContainerHigh,
            shadowElevation = CardElevation,
            modifier = modifier.fillMaxWidth(),
            content = content,
        )
        return
    }
    val colors = LocalPersonality.current.colors
    val spec = dockGlassSpec(glass, colors)
    val density = LocalDensity.current
    // Plain holder read in the draw phase; snapshot state here recomposed the
    // card every frame while it moved during a tab switch.
    val origin = remember { arrayOf(Offset.Zero) }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .trackDockOrigin { origin[0] = it }
                .shadow(spec.shadowElevation, spec.shape, clip = false),
    ) {
        Box(
            modifier =
                Modifier
                    .matchParentSize()
                    .dockGlassBackground(
                        spec = spec,
                        backdrop = backdrop,
                        cardOrigin = { origin[0] },
                        blurRadiusPx = with(density) { (glass.blur.coerceIn(0f, 1f) * 28).dp.toPx() },
                    ),
        )
        content()
    }
}

// Style three: a liquid pill slides under the selected tab. Tap selects, and
// dragging sideways moves the pill with the finger; releasing snaps to the
// nearest tab and switches to it.
@Composable
private fun LiquidSliderNavRow(
    state: KomiTabCardState,
    items: ImmutableList<KomiNavItem>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    val colors = LocalPersonality.current.colors
    val glass = LocalDockGlass.current
    val spec = dockGlassSpec(glass, colors)
    val motion = LocalPersonality.current.motion
    val scope = rememberCoroutineScope()
    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val targetIndex = state.sliderTarget ?: selectedIndex
    LaunchedEffect(selectedIndex) {
        if (!state.sliderInitialized) {
            state.sliderInitialized = true
            state.sliderPosition.snapTo(selectedIndex.toFloat())
        }
    }
    LaunchedEffect(targetIndex) {
        if (state.sliderInitialized) {
            state.sliderPosition.animateTo(targetIndex.toFloat(), motion.bouncySpatial())
        }
    }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs)) {
        val itemWidth = if (items.isEmpty()) 0.dp else maxWidth / items.size
        val density = LocalDensity.current
        val itemWidthPx = with(density) { itemWidth.toPx() }.coerceAtLeast(1f)
        Box(
            modifier =
                Modifier
                    .offset(x = itemWidth * state.sliderPosition.value)
                    .widthIn(min = itemWidth, max = itemWidth)
                    .height(52.dp)
                    .clip(CircleShape)
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            listOf(spec.highlight, colors.onSurface.copy(alpha = 0.14f)),
                        ),
                    ),
        )
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .pointerInput(items, selectedIndex) {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                state.sliderInitialized = true
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val next =
                                    (state.sliderPosition.value + dragAmount / itemWidthPx)
                                        .coerceIn(0f, (items.size - 1).coerceAtLeast(0).toFloat())
                                scope.launch { state.sliderPosition.snapTo(next) }
                            },
                            onDragEnd = {
                                val nearest =
                                    state.sliderPosition.value
                                        .roundToInt()
                                        .coerceIn(0, (items.size - 1).coerceAtLeast(0))
                                state.sliderTarget = nearest
                                if (items.isNotEmpty() && items[nearest].id != selectedId) {
                                    onSelect(items[nearest].id)
                                }
                            },
                            onDragCancel = {
                                state.sliderTarget = selectedIndex
                            },
                        )
                    },
        ) {
            items.forEachIndexed { index, item ->
                val selected = item.id == selectedId
                val proximity = if (selected) 1f else 0f
                val tint by animateColorAsState(
                    targetValue =
                        when {
                            selected -> colors.onSurface
                            else -> colors.onSurfaceVariant
                        },
                    label = "dockSliderTint",
                )
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .height(52.dp)
                            .clip(CircleShape)
                            .clickable {
                                state.sliderInitialized = true
                                state.sliderTarget = index
                                onSelect(item.id)
                            }.testTag(KomiTestTags.navItem(item.id)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    KomiBadgedBox(
                        badge = { KomiBadge(count = item.badgeCount, size = KomiBadgeSize.Sm) },
                        modifier =
                            Modifier.graphicsLayer {
                                val s = 1f + proximity * 0.22f
                                scaleX = s
                                scaleY = s
                            },
                    ) {
                        Icon(
                            imageVector = if (selected) item.selectedIcon ?: item.icon else item.icon,
                            contentDescription = null,
                            tint = tint,
                        )
                    }
                    KomiText(
                        text = item.label,
                        modifier = Modifier.testTag(KomiTestTags.navLabel(item.id)),
                        role = KomiTextRole.LabelSmall,
                        color = tint,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// Each tab screen draws its own card; matched across a tab switch, it stays where it is.
@Composable
private fun tabSwitchModifier(): Modifier {
    val sharedScope = LocalSharedTransitionScope.current
    val visibilityScope = LocalAnimatedVisibilityScope.current
    if (sharedScope == null || visibilityScope == null) return Modifier
    return with(sharedScope) {
        Modifier.sharedElement(rememberSharedContentState(key = SHARED_KEY), visibilityScope)
    }
}

// The current tab's icon, standing in for the folded row; a dot when any tab has news.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TabToggle(
    item: KomiNavItem?,
    anyBadge: Boolean,
    onClick: () -> Unit,
) {
    if (item == null) return
    KomiBadgedBox(badge = { if (anyBadge) KomiBadge(dot = true) }) {
        FilledTonalIconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
            Icon(imageVector = item.selectedIcon ?: item.icon, contentDescription = stringResource(Res.string.show_tabs))
        }
    }
}

// On a tab without a search of its own, the field opens Search.
@Composable
private fun SearchPill(onClick: () -> Unit) {
    val personality = LocalPersonality.current
    val colors = personality.colors
    val container = (personality as? ClassicPersonality)?.colorScheme?.surfaceContainerHighest ?: colors.surfaceContainer
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = container,
        modifier = Modifier.fillMaxWidth().height(SearchPillHeight),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Icon(imageVector = Icons.Rounded.Search, contentDescription = null, tint = colors.onSurfaceVariant)
            KomiText(
                text = stringResource(Res.string.search_repositories_hint),
                role = KomiTextRole.Reading,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val SHARED_KEY = "komi-tab-card"

// The search row and the card's margins: what the folded card covers above the navigation bar.
private val FoldedHeight = 80.dp

private val CardCorner = 28.dp

private val CardElevation = 6.dp

private val SearchRowHeight = 64.dp

private val SearchPillHeight = 48.dp
