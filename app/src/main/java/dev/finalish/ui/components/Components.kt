package dev.finalish.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.finalish.R
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import dev.finalish.core.model.ImageRef
import dev.finalish.core.model.MediaKind
import dev.finalish.core.model.User
import dev.finalish.core.util.Format
import dev.finalish.ui.theme.Motion
import dev.finalish.ui.theme.Palette
import dev.finalish.ui.theme.statusColor

/**
 * Subtle press-down scale for a tactile feel on every tappable card.
 * Delegates click/long-click, focus/keyboard, scroll-delay, semantics and haptics to
 * Foundation's [combinedClickable] with a lightweight [IndicationNodeFactory] (no `composed {}`).
 */
fun Modifier.pressable(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    scaleTo: Float = 0.965f,
    enabled: Boolean = true,
    /** What accessibility services announce; most pressables are buttons. */
    role: Role? = Role.Button,
): Modifier = this.combinedClickable(
    interactionSource = null,
    indication = PressScaleIndication(scaleTo),
    enabled = enabled,
    role = role,
    hapticFeedbackEnabled = true,
    onLongClick = onLongClick,
    onClick = onClick,
)

private data class PressScaleIndication(private val scaleTo: Float) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PressScaleNode(interactionSource, scaleTo)
}

private class PressScaleNode(
    private val interactionSource: InteractionSource,
    private val scaleTo: Float,
) : Modifier.Node(), DrawModifierNode {
    private var anim: Animatable<Float, AnimationVector1D>? = null
    private var collectJob: Job? = null
    private var animJob: Job? = null

    override fun onAttach() {
        collectJob = coroutineScope.launch {
            var pressCount = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        pressCount++
                        animateScale(scaleTo)
                    }
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        pressCount = (pressCount - 1).coerceAtLeast(0)
                        if (pressCount == 0) animateScale(1f)
                    }
                }
            }
        }
    }

    private fun animateScale(target: Float) {
        if (!isAttached) return
        val a = anim ?: if (target == 1f) return else Animatable(1f).also {
            anim = it
            invalidateDraw()
        }
        animJob?.cancel()
        animJob = coroutineScope.launch {
            a.animateTo(target, Motion.snappy()) {
                if (isAttached) invalidateDraw()
            }
        }
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        animJob?.cancel()
        animJob = null
        anim = null
    }

    override fun onReset() {
        collectJob?.cancel()
        collectJob = null
        animJob?.cancel()
        animJob = null
        anim = null
        if (isAttached) invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        val s = anim?.value ?: 1f
        if (s == 1f) {
            drawContent()
        } else {
            scale(s, s) { this@draw.drawContent() }
        }
    }
}

private val ShimmerColors = listOf(Color.Transparent, Palette.Surface3, Color.Transparent)

/**
 * Animated skeleton placeholder. Runs in a [Modifier.Node] with a size-cached gradient brush
 * translated per frame (zero allocations per frame, zero recompositions) and respects reduced motion.
 */
fun Modifier.shimmer(shape: Shape = RoundedCornerShape(10.dp)): Modifier =
    this.clip(shape).then(ShimmerElement)

private data object ShimmerElement : ModifierNodeElement<ShimmerNode>() {
    override fun create() = ShimmerNode()
    override fun update(node: ShimmerNode) = Unit
    override fun InspectorInfo.inspectableProperties() { name = "shimmer" }
}

private class ShimmerNode : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode, ObserverModifierNode {
    private var startPhase = 0f
    private var phase = 0f
    private var reducedMotion = false
    private var job: Job? = null
    private var cachedWidth = -1f
    private var cachedHeight = -1f
    private var cachedBand = 0f
    private var cachedBrush: Brush? = null

    override fun onAttach() {
        startPhase = (android.os.SystemClock.uptimeMillis() % SHIMMER_MS) / SHIMMER_MS.toFloat()
        phase = startPhase
        onObservedReadsChanged()
    }

    override fun onObservedReadsChanged() {
        observeReads {
            reducedMotion = currentValueOf(dev.finalish.ui.theme.LocalReducedMotion)
        }
        if (reducedMotion) {
            job?.cancel()
            job = null
            invalidateDraw()
        } else if (job == null && isAttached) {
            job = coroutineScope.launch {
                var firstMs = Long.MIN_VALUE
                while (isActive) {
                    withFrameMillis { frameMs ->
                        if (firstMs == Long.MIN_VALUE) firstMs = frameMs
                        phase = (((frameMs - firstMs) % SHIMMER_MS) / SHIMMER_MS.toFloat() + startPhase) % 1f
                        invalidateDraw()
                    }
                }
            }
        }
    }

    override fun onDetach() {
        job?.cancel()
        job = null
    }

    override fun ContentDrawScope.draw() {
        drawRect(Palette.Surface2)
        if (!reducedMotion) {
            val w = size.width
            val h = size.height
            if (w > 0f && h > 0f) {
                if (cachedBrush == null || cachedWidth != w || cachedHeight != h) {
                    cachedWidth = w
                    cachedHeight = h
                    cachedBand = maxOf(w * 0.6f, 120.dp.toPx())
                    cachedBrush = Brush.linearGradient(
                        colors = ShimmerColors,
                        start = Offset.Zero,
                        end = Offset(cachedBand, h * 0.4f),
                    )
                }
                val x = phase * (w + 2f * cachedBand) - cachedBand
                translate(left = x) {
                    drawRect(brush = cachedBrush!!, topLeft = Offset(-x, 0f), size = size)
                }
            }
        }
        drawContent()
    }
}

private const val SHIMMER_MS = 1400L

/** Signed media URLs rotate their query string; cache by (a hash of) the path instead. */
fun stableImageKey(url: String): String = dev.finalish.core.model.linkImageKey(url)

/**
 * A request for [url] cached under [key]. Without a URL (a value read back from the disk cache,
 * which keeps no signed links) only the image cache can answer: the image shows offline if it was
 * seen before, and the request fails otherwise, with no network call.
 */
fun cachedImageRequest(context: android.content.Context, url: String?, key: String): ImageRequest =
    ImageRequest.Builder(context)
        // A host that never resolves (RFC 2606): the request only exists to reach the cache by key.
        .data(url ?: "https://image-cache.invalid/${android.net.Uri.encode(key)}")
        .memoryCacheKey(key)
        .diskCacheKey(key)
        .apply { if (url == null) networkCachePolicy(CachePolicy.DISABLED) }
        .build()

/**
 * A remote image. [cacheKey] names it in the image cache (by default the URL without its signed
 * query); with a key and no [url] it shows the cached copy, if any.
 */
@Composable
fun RemoteImage(
    url: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = null,
    cacheKey: String? = null,
    fallback: @Composable () -> Unit = { Box(Modifier.fillMaxSize().background(Palette.Surface2)) },
) {
    val key = cacheKey ?: url?.let(::stableImageKey)
    if (key == null) {
        Box(modifier) { fallback() }
        return
    }
    val context = LocalContext.current
    // Keyed on the stable key: a refresh that only rotated the signature keeps the image (and its
    // loading state) instead of starting over. A link arriving for a cache-only request does restart it.
    val request = remember(key, url == null) { cachedImageRequest(context, url, key) }
    LoadingImage(request, modifier, contentScale, contentDescription, onError = { fallback() })
}

/** [RemoteImage] for an [ImageRef]: its key, and its signed link when there is one. */
@Composable
fun RemoteImage(
    image: ImageRef?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = null,
    fallback: @Composable () -> Unit = { Box(Modifier.fillMaxSize().background(Palette.Surface2)) },
) = RemoteImage(image?.url, modifier, contentScale, contentDescription, cacheKey = image?.key, fallback = fallback)

/** Tries each image in turn until one loads (signed renditions can fail server-side). */
@Composable
fun RemoteImageChain(
    images: List<ImageRef>,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    fallback: @Composable () -> Unit = { Box(Modifier.fillMaxSize().background(Palette.Surface2)) },
) {
    // Keyed on the stable keys, so rotated signatures don't restart the chain; links arriving for
    // a chain that only had the cache to go on do.
    val keys = remember(images) { images.map { it.key } }
    val linked = remember(images) { images.map { it.url != null } }
    var index by remember(keys, linked) { androidx.compose.runtime.mutableIntStateOf(0) }
    val image = images.getOrNull(index)
    if (image == null) {
        Box(modifier) { fallback() }
        return
    }
    val context = LocalContext.current
    val request = remember(image.key, image.url == null) { cachedImageRequest(context, image.url, image.key) }
    LoadingImage(request, modifier, contentScale, contentDescription = null, onError = {
        if (index < images.lastIndex) androidx.compose.runtime.SideEffect { index++ } else fallback()
    })
}

/**
 * The image over a shimmer while it loads, or [onError] if it fails. A plain AsyncImage with the
 * placeholder beside it: SubcomposeAsyncImage subcomposes every cell, which made long grids stutter.
 * State transitions are bucketed and read in a dedicated overlay scope so Empty→Loading never
 * recomposes and Success drops the shimmer without recomposing AsyncImage.
 */
@Composable
private fun LoadingImage(
    request: ImageRequest,
    modifier: Modifier,
    contentScale: ContentScale,
    contentDescription: String?,
    onError: @Composable () -> Unit,
) {
    val phase = remember(request) { mutableIntStateOf(IMAGE_LOADING) }
    Box(modifier) {
        LoadingImagePlaceholder(phase = { phase.intValue }, onError = onError, modifier = Modifier.matchParentSize())
        AsyncImage(
            model = request,
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = Modifier.matchParentSize(),
            onState = { s ->
                val next = when (s) {
                    is AsyncImagePainter.State.Success -> IMAGE_SUCCESS
                    is AsyncImagePainter.State.Error -> IMAGE_ERROR
                    else -> IMAGE_LOADING
                }
                if (phase.intValue != next) phase.intValue = next
            },
        )
    }
}

@Composable
private fun LoadingImagePlaceholder(phase: () -> Int, onError: @Composable () -> Unit, modifier: Modifier) {
    when (phase()) {
        IMAGE_SUCCESS -> Unit
        IMAGE_ERROR -> onError()
        else -> Box(modifier.shimmer(RoundedCornerShape(0.dp)))
    }
}

private const val IMAGE_LOADING = 0
private const val IMAGE_SUCCESS = 1
private const val IMAGE_ERROR = 2

@Composable
@Suppress("ModifierParameter") // size reads naturally as the second positional argument
fun Avatar(user: User?, size: Dp = 28.dp, modifier: Modifier = Modifier, ring: Color? = null) {
    val name = user?.displayName ?: "?"
    val hue = (name.hashCode() and 0xFFFFFF) % 360
    val bg = Color.hsl(hue.toFloat(), 0.45f, 0.38f)
    Box(
        modifier
            .size(size)
            // Optional colour ring (the user's colour), with a thin gap like Frame.io.
            .then(if (ring != null) Modifier.border(1.5.dp, ring, CircleShape).padding(2.5.dp) else Modifier)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            Format.initials(name),
            color = Color.White,
            fontSize = (size.value * 0.38f).sp,
            fontWeight = FontWeight.SemiBold,
        )
        // Over the initials; a copy from the disk cache has only the key, so it shows if cached.
        user?.avatar?.let { RemoteImage(it, Modifier.fillMaxSize(), fallback = {}) }
    }
}

/**
 * A stable colour per person, used for avatar rings, timeline markers and ranges.
 * Frame.io doesn't expose its own assignment through the API, so this derives one
 * from the user's id from a similar palette.
 */
fun userColor(user: User?): Color {
    val key = user?.id ?: user?.email ?: user?.name ?: return Palette.AccentBright
    return UserPalette[(key.hashCode() and 0x7FFFFFFF) % UserPalette.size]
}

private val UserPalette = listOf(
    Color(0xFFE8508F), // pink
    Color(0xFF7ED321), // green
    Color(0xFF2FA6F7), // blue
    Color(0xFFD63BD6), // magenta
    Color(0xFFF5A623), // orange
    Color(0xFF9B6BFF), // violet
    Color(0xFF2BD9C2), // teal
    Color(0xFFFF5A5A), // red
    Color(0xFFF8D51C), // yellow
)

@Composable
fun StatusPill(label: String?, modifier: Modifier = Modifier, compact: Boolean = false) {
    if (label.isNullOrBlank()) return
    val color = statusColor(label)
    Row(
        modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = if (compact) 6.dp else 9.dp, vertical = if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(5.dp))
        Text(
            label,
            color = color,
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

@Composable
fun RatingStars(
    value: Int,
    max: Int = 5,
    size: Dp = 16.dp,
    onChange: ((Int) -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(if (onChange != null) 0.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 1..max) {
            val filled = i <= value
            if (onChange != null) {
                val starDesc = if (value == i) stringResource(R.string.common_clear_rating)
                else stringResource(R.string.common_rate_star, i, max)
                Box(
                    Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onChange(if (value == i) 0 else i)
                        }
                        .semantics {
                            contentDescription = starDesc
                            selected = filled
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (filled) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                        contentDescription = null,
                        tint = if (filled) Palette.Amber else Palette.TextTertiary,
                        modifier = Modifier.size(size),
                    )
                }
            } else {
                Icon(
                    if (filled) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                    contentDescription = null,
                    tint = if (filled) Palette.Amber else Palette.TextTertiary,
                    modifier = Modifier.size(size),
                )
            }
        }
    }
}

fun MediaKind.icon(): ImageVector = when (this) {
    MediaKind.Folder -> Icons.Rounded.Folder
    MediaKind.Video -> Icons.Rounded.Movie
    MediaKind.Image -> Icons.Rounded.Image
    MediaKind.Audio -> Icons.Rounded.AudioFile
    MediaKind.Pdf -> Icons.AutoMirrored.Rounded.Article
    MediaKind.Other -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

/**
 * Short uppercase format badge for placeholder tiles (no thumbnail), e.g. `PRORES`, `BRAW`, `R3D`, `PSD`, `WAV`.
 */
fun placeholderExtensionBadge(asset: dev.finalish.core.model.Asset): String? {
    if (asset.isFolder) return null
    val codec = asset.meta("Video Codec")?.textValue?.trim()?.lowercase().orEmpty()
    when {
        codec.contains("prores") -> return "PRORES"
        codec.contains("dnxhr") -> return "DNXHR"
        codec.contains("dnxhd") -> return "DNXHD"
        codec.contains("arriraw") -> return "ARRI"
    }
    val name = asset.media.name
    if ('.' !in name) return null
    val ext = name.substringAfterLast('.', "").trim()
    if (ext.length !in 2..6 || !ext.all { it.isLetterOrDigit() }) return null
    return ext.uppercase(java.util.Locale.US)
}

@Composable
fun KindPlaceholder(kind: MediaKind, modifier: Modifier = Modifier, badge: String? = null) {
    Box(
        modifier.background(
            Brush.linearGradient(listOf(Palette.Surface3, Palette.Surface2)),
        ),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(kind.icon(), null, tint = Palette.TextTertiary, modifier = Modifier.size(if (badge != null) 26.dp else 30.dp))
            if (!badge.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    badge,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp),
                    color = Palette.TextSecondary,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0x38000000))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
    }
}

@Suppress("ModifierParameter") // the message reads naturally as the third positional argument
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    message: String? = null,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    /** Show the Final(ish) mark instead of [icon] (empty folders, first-run states). */
    brand: Boolean = false,
    /** Tint for problem states (errors use red, waiting uses amber). */
    tone: Color? = null,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 36.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(if (brand) 96.dp else 72.dp)
                .clip(if (tone != null) androidx.compose.foundation.shape.CircleShape else RoundedCornerShape(if (brand) 28.dp else 22.dp))
                .background(
                    when {
                        brand -> Palette.AccentContainer
                        tone != null -> tone.copy(alpha = 0.16f)
                        else -> Palette.Surface2
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (brand) BrandMark(64.dp, pairs = 2)
            else Icon(icon, null, tint = tone ?: Palette.AccentBright, modifier = Modifier.size(32.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        if (message != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(22.dp))
            PrimaryButton(actionLabel, onAction)
        }
    }
}

/** [retrying]: the screen keeps refreshing by itself (AutoRefresh), so say so and offer "Retry now". */
@Composable
fun ErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier, retrying: Boolean = false) =
    EmptyState(
        Icons.Rounded.CloudOff, stringResource(R.string.common_couldnt_load),
        if (retrying) stringResource(R.string.common_retrying_shortly, message.trimEnd('.', ' ')) else message,
        modifier, if (retrying) stringResource(R.string.common_retry_now) else stringResource(R.string.common_try_again), onRetry, tone = Palette.Red,
    )

/** The default network as the transfers see it; updates live. */
@androidx.compose.runtime.Immutable
data class NetworkStatus(val online: Boolean, val metered: Boolean)

@Composable
fun rememberNetworkStatus(): NetworkStatus {
    val context = androidx.compose.ui.platform.LocalContext.current
    val cm = remember { context.getSystemService(android.net.ConnectivityManager::class.java) }
    fun statusOf(caps: android.net.NetworkCapabilities?) = NetworkStatus(
        online = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        metered = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
    )
    var status by remember { mutableStateOf(statusOf(cm.getNetworkCapabilities(cm.activeNetwork))) }
    androidx.compose.runtime.DisposableEffect(cm) {
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                status = statusOf(caps)
            }
            override fun onLost(network: android.net.Network) {
                // The default network went away; a new one (if any) reports itself via onCapabilitiesChanged.
                status = NetworkStatus(online = false, metered = true)
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        onDispose { runCatching { cm.unregisterNetworkCallback(cb) } }
    }
    return status
}

/** True while the device has a validated internet connection; updates live. */
@Composable
fun rememberIsOnline(): Boolean = rememberNetworkStatus().online

/** Amber banner shown while offline: cached copies stay usable, writes are queued. */
@Composable
fun OfflineBanner(modifier: Modifier = Modifier) {
    val online = rememberIsOnline()
    androidx.compose.animation.AnimatedVisibility(!online, modifier = modifier) { OfflineBannerContent() }
}

@Composable
fun OfflineBannerContent() {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.Amber.copy(alpha = 0.16f)).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CloudOff, null, tint = Palette.Amber, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        val offlineTitle = stringResource(R.string.common_offline_title)
        val offlineBody = stringResource(R.string.common_offline_body)
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) { append(offlineTitle) }
                append(" ")
                append(offlineBody)
            },
            style = MaterialTheme.typography.bodySmall, color = Palette.Amber,
        )
    }
}

@Composable
fun PrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Palette.Accent,
            contentColor = Palette.OnAccent,
            disabledContainerColor = Palette.Surface3,
            disabledContentColor = Palette.TextTertiary,
        ),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun SecondaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Palette.Surface3, contentColor = Palette.Text),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 22.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextTertiary,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** Translucent round button for overlays on top of media. */
@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    tint: Color = Color.Unspecified,
    active: Boolean = false,
) {
    val iconTint = if (tint != Color.Unspecified) tint else if (active) Palette.OnAccent else Color.White
    Box(
        modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .pressable(onClick, scaleTo = 0.9f),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(if (active) Palette.Accent else Color(0x66000000))
                .border(1.dp, Color(0x1FFFFFFF), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription, tint = iconTint, modifier = Modifier.size(size * 0.5f))
        }
    }
}

/**
 * Progress for something that is moving (uploads, downloads): Material 3's wavy bar.
 * Paused or waiting work uses a plain straight bar instead, so the two read differently at a glance.
 */
@Composable
fun TransferProgress(progress: Float, modifier: Modifier = Modifier, moving: Boolean = true, color: Color = Palette.Accent) {
    // Workers report in steps; ease between them so the bar glides instead of jumping. The animated
    // values are read only while drawing, so each frame redraws the bar without recomposing it.
    val eased = androidx.compose.animation.core.animateFloatAsState(progress.coerceIn(0f, 1f), Motion.gentle(), label = "progress")
    if (moving && !dev.finalish.ui.theme.LocalReducedMotion.current) {
        // Our own wave (the Material 3 expressive one isn't public in this version): the filled part
        // is a gentle sine that slowly travels, the rest is a flat track.
        val phase = androidx.compose.animation.core.rememberInfiniteTransition(label = "wave").animateFloat(
            0f, (2 * Math.PI).toFloat(),
            androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(1400, easing = androidx.compose.animation.core.LinearEasing)),
            label = "phase",
        )
        val track = Palette.Surface4
        val path = remember { androidx.compose.ui.graphics.Path() }
        androidx.compose.foundation.Canvas(modifier.fillMaxWidth().height(10.dp)) {
            val w = size.width
            val cy = size.height / 2
            val stroke = 3.dp.toPx()
            val amp = 1.8.dp.toPx()
            val wave = 14.dp.toPx()
            val end = (w * eased.value.coerceIn(0f, 1f))
            val gap = 4.dp.toPx()
            val shift = phase.value
            if (end + gap < w) drawLine(track, androidx.compose.ui.geometry.Offset(end + gap, cy), androidx.compose.ui.geometry.Offset(w, cy), stroke, androidx.compose.ui.graphics.StrokeCap.Round)
            if (end > 1f) {
                path.rewind()
                var x = 0f
                path.moveTo(0f, cy + amp * kotlin.math.sin(shift))
                while (x < end) {
                    x = (x + 4f).coerceAtMost(end)
                    path.lineTo(x, cy + amp * kotlin.math.sin(x / wave * 2 * Math.PI.toFloat() + shift))
                }
                drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
        }
    } else {
        androidx.compose.material3.LinearProgressIndicator(
            progress = { eased.value },
            modifier = modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
            color = if (moving) color else Palette.Amber,
            trackColor = Palette.Surface4,
            drawStopIndicator = {},
        )
    }
}

/** From this width on (Material's "expanded" class: tablets, unfolded phones) layouts go wide. */
internal val WIDE_LAYOUT = 840.dp
private val READABLE_WIDTH = 720.dp

/**
 * Centers [content] at a readable width when [wide]; otherwise it fills the space as before. The
 * content stays in the same place in the tree either way, so crossing the threshold (rotating a
 * foldable) keeps its state.
 */
@Composable
fun ReadableWidth(wide: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(if (wide) Modifier.fillMaxHeight().widthIn(max = READABLE_WIDTH) else Modifier.fillMaxSize()) { content() }
    }
}

/**
 * Width taken by the side bar on the left of the content (Home on wide screens). Bottom sheets
 * opened from that content shift right by half of it, so they sit centred on the content.
 */
val LocalSideBarWidth = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

/** True on tablets and unfolded phones: the window is at least [WIDE_LAYOUT] wide. */
@Composable
fun isWideWindow(): Boolean {
    val width = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
    return with(androidx.compose.ui.platform.LocalDensity.current) { width.toDp() } >= WIDE_LAYOUT
}

/** A whole secondary screen (lists, forms) at a readable width on wide screens, over the app background. */
@Composable
fun ReadableScreen(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.Ink)) {
        ReadableWidth(maxWidth >= WIDE_LAYOUT, content)
    }
}
