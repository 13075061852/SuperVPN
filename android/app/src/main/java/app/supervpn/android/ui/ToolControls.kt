package app.supervpn.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PinnedToolList(
    state: LazyListState,
    title: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    filters: @Composable () -> Unit,
    status: @Composable () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 360.dp
        val paired = compact && maxWidth >= 568.dp
        val cell = Modifier.fillMaxWidth(if (paired) 0.49f else 1f)
        val gap = if (compact) 4.dp else 8.dp
        // Keep a list row reachable even when the keyboard or large text leaves very little room.
        val headerLimit = (maxHeight - 74.dp).coerceAtLeast(56.dp)
        Column(Modifier.fillMaxSize()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().heightIn(max = headerLimit)
                    .verticalScroll(rememberScrollState())
                    .padding(start = SectionGap, end = SectionGap, top = if (compact) 0.dp else 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                Column(cell) { title() }
                Column(cell) { controls() }
                Column(cell) { filters() }
                Column(cell) { status() }
            }
            ScrollDivider(state.canScrollBackward)
            LazyColumn(
                state = state,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = SectionGap, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun <T> ToolChoices(
    choices: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalSuperVpnColors.current.isDark
    val selection = if (dark) colors.primaryContainer else colors.surface
    val activeColor = if (dark) colors.onPrimaryContainer else colors.primary
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()
            .background(colors.surfaceVariant, RoundedCornerShape(CardRadius)).padding(3.dp)
            .selectionTrack(choices.indexOfFirst { it.first == selected }, choices.size, selection, 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((value, title) in choices) {
            val active = value == selected
            val foreground by animateColorAsState(
                if (!enabled) colors.onSurface.copy(alpha = 0.5f)
                else if (active) activeColor else colors.onSurfaceVariant,
                tween(190), label = "选项文字",
            )
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                    .pressSelectable(
                        pressedScale = 0.94f,
                        selected = active,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { if (!active) onSelect(value) },
                    )
                    .heightIn(min = 42.dp).padding(horizontal = 2.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    title, color = foreground,
                    style = MaterialTheme.typography.titleSmall.copy(lineHeight = 18.sp, lineBreak = LineBreak.Heading),
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun ToolSearch(query: String, hint: String, onUpdate: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onUpdate,
        placeholder = { Text(hint, fontSize = 13.sp) },
        leadingIcon = { Icon(AppIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
        trailingIcon = if (query.isEmpty()) null else {
            {
                IconButton(onClick = { onUpdate("") }) {
                    Icon(AppIcons.Plus, contentDescription = "清除搜索", modifier = Modifier.size(18.dp).rotate(45f))
                }
            }
        },
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        ),
        textStyle = MaterialTheme.typography.bodyMedium,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        singleLine = true,
        shape = RoundedCornerShape(CardRadius),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun ToolConfirmation(
    title: String,
    message: String,
    confirm: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(CardRadius),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(message, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
