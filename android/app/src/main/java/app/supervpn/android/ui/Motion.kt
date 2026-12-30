package app.supervpn.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterIsInstance

private val Settle = CubicBezierEasing(0.2f, 0f, 0f, 1f)

@Composable
internal fun <T> PageTransition(
    targetState: T,
    forward: (from: T, to: T) -> Boolean,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val distance = with(LocalDensity.current) { 28.dp.roundToPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    AnimatedContent(
        targetState = targetState, modifier = modifier, label = label,
        transitionSpec = {
            val shift = if (forward(initialState, targetState) != rtl) distance else -distance
            val enter = slideInHorizontally(tween(225, easing = Settle)) { shift }
            val exit = slideOutHorizontally(tween(145)) { -shift / 3 }
            (enter togetherWith exit).using(null)
        },
    ) { page ->
        val opacity = transition.animateFloat(
            transitionSpec = {
                if (this.targetState == EnterExitState.Visible) tween(165, easing = LinearOutSlowInEasing)
                else tween(145, easing = FastOutLinearInEasing)
            },
            label = "页面显隐",
        ) { if (it == EnterExitState.Visible) 1f else 0f }
        // A second tap at the same point can otherwise flip a switch on a still invisible page.
        val visible by remember(opacity) { derivedStateOf { opacity.value >= 0.85f } }
        val leaving = page != targetState
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value }
                .background(MaterialTheme.colorScheme.background)
                .then(if (leaving) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
            content(page)
            if (leaving || !visible) {
                Box(Modifier.matchParentSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                    }
                })
            }
        }
    }
}

/** Draw a single moving selection without changing the layout or tap targets. */
@Composable
internal fun Modifier.selectionTrack(
    index: Int,
    count: Int,
    color: Color,
    radius: Dp,
    tabIcons: Boolean = false,
): Modifier {
    val position = animateFloatAsState(index.toFloat(), tween(245, easing = Settle), label = "选项滑块")
    return drawBehind {
        if (index !in 0 until count) return@drawBehind
        val slot = size.width / count
        val center = (position.value + 0.5f) * slot
        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - center else center
        val width = if (tabIcons) minOf(48.dp.toPx(), slot) else slot
        val height = if (tabIcons) 30.dp.toPx() else size.height
        val top = if (tabIcons) 6.dp.toPx() else 0f
        drawRoundRect(color, Offset(x - width / 2, top), Size(width, height), CornerRadius(radius.toPx()))
    }
}

/** Observe the existing press rather than delaying onClick or competing with a list's scroll gesture. */
@Composable
internal fun Modifier.pressFeedback(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.975f,
): Modifier {
    val scale = remember(interactionSource) { Animatable(1f) }
    LaunchedEffect(interactionSource, pressedScale) {
        interactionSource.interactions.filterIsInstance<PressInteraction>().collectLatest { event ->
            when (event) {
                is PressInteraction.Press -> scale.animateTo(pressedScale, tween(85, easing = Settle))
                is PressInteraction.Release -> {
                    // Clickables inside a scrolling parent can emit a press and release in the same frame.
                    if (scale.value > pressedScale) scale.animateTo(pressedScale, tween(50))
                    scale.animateTo(1f, tween(185, easing = Settle))
                }
                is PressInteraction.Cancel -> scale.animateTo(1f, tween(95))
            }
        }
    }
    return graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }
}

@Composable
internal fun Modifier.pressClickable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    onClickLabel: String? = null,
    pressedScale: Float = 0.975f,
    onClick: () -> Unit,
): Modifier {
    val source = remember { MutableInteractionSource() }
    return pressFeedback(source, pressedScale).clickable(
        interactionSource = source, indication = LocalIndication.current,
        enabled = enabled, role = role, onClickLabel = onClickLabel, onClick = onClick,
    )
}

@Composable
internal fun Modifier.pressSelectable(
    selected: Boolean,
    enabled: Boolean = true,
    role: Role? = Role.RadioButton,
    pressedScale: Float = 0.975f,
    onClick: () -> Unit,
): Modifier {
    val source = remember { MutableInteractionSource() }
    return pressFeedback(source, pressedScale).selectable(
        selected = selected, interactionSource = source, indication = LocalIndication.current,
        enabled = enabled, role = role, onClick = onClick,
    )
}
