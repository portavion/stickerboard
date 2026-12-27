package com.portavion.stickerboard

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal sealed interface Block {
    data class Para(val text: String) : Block
    data class Bullets(val items: List<String>) : Block
}

internal data class Section(val heading: String, val blocks: List<Block>)

internal data class PolicyDoc(
    val effective: LocalDate,
    val webCopy: String,
    val contact: String,
    val sections: List<Section>,
)

private val dataSafetyAnswers = listOf(
    "The developer collects and shares no personal data through stickerboard. You choose when to share stickers or export backups.",
    "Encryption in transit does not apply because stickerboard sends no data to the developer.",
    "There is no account or server data to delete. You can delete your stickers and backups yourself.",
    "stickerboard has not had an independent security review.",
)

internal enum class Sdk(val marker: String, val disclosure: String) {
    MlKitSubjectSegmentation(
        "com.google.mlkit.vision.segmentation.subject.SubjectSegmentation",
        "ML Kit subject segmentation runs on the device. Play services may download the model. stickerboard uploads nothing.",
    ),
    FirebaseAnalytics(
        "com.google.firebase.analytics.FirebaseAnalytics",
        "Firebase Analytics collects app interaction and device identifiers.",
    ),
    FirebaseCrashlytics(
        "com.google.firebase.crashlytics.FirebaseCrashlytics",
        "Crashlytics collects crash logs and device identifiers.",
    ),
    PlayBilling(
        "com.android.billingclient.api.BillingClient",
        "Play Billing handles purchases. Google processes payment data.",
    ),
    AdMob(
        "com.google.android.gms.ads.MobileAds",
        "AdMob collects advertising identifiers.",
    );

    /** Checks whether [classpath] can load this SDK's marker without initializing it. */
    fun isPresent(classpath: ClassLoader): Boolean =
        try {
            Class.forName(marker, false, classpath)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
}

internal val stickerboardPolicy = PolicyDoc(
    effective = LocalDate.of(2026, 12, 27),
    webCopy = "https://sticker.portavion.net/privacy/",
    contact = "portalier.g@gmail.com",
    sections = listOf(
        Section(
            "The short version",
            listOf(
                Block.Bullets(
                    listOf(
                        "stickerboard has no accounts or analytics and needs no internet or photo library permission.",
                        "Your sticker library lives in private storage on your phone.",
                        "Send and Copy can give the current app access to the selected sticker. Copy also puts it on the clipboard.",
                        "Uninstalling removes your library. Exported backups and copies saved by other apps remain.",
                    )
                )
            ),
        ),
        Section(
            "Where your stickers live",
            listOf(
                Block.Para("stickerboard stores your stickers, edits, favourites and recent selections on your phone. Android cloud backup is off for this app."),
                Block.Para("The only permission stickerboard requests is a signature permission that AndroidX uses to protect internal messages. It gives no access to your photos or other personal data."),
            ),
        ),
        Section(
            "Adding stickers",
            listOf(
                Block.Para("You add stickers with the photo picker, by sharing an image to stickerboard, or by pasting."),
                Block.Para("Each path copies the image you picked into stickerboard's own folder. The original is untouched."),
                Block.Para("stickerboard does not browse your gallery. The system picker hands over only what you selected. That is why there is no photo permission."),
            ),
        ),
        Section(
            "Sending and copying stickers",
            listOf(
                Block.Para("When you send a sticker, the keyboard gives the current app read access to that image. If the app cannot accept it directly, the keyboard puts it on the clipboard."),
                Block.Para("Tapping Copy puts the sticker on the clipboard and can give the current app read access even if you never tap Send or paste it."),
                Block.Para("Android may show a clipboard preview. Apps that receive a sticker can save or share their own copies under their privacy policies."),
            ),
        ),
        Section(
            "Backing up to a zip",
            listOf(
                Block.Para("Export saves a zip file to the location you choose. If you choose a cloud service, that provider can store the backup online under its own privacy policy."),
                Block.Para("Import reads the zip file you select and leaves that backup in place."),
            ),
        ),
        Section(
            "The cutout tool",
            listOf(
                Block.Para("Cutouts run offline on your phone. The app includes the BiRefNet-lite model and uses LiteRT to process your image locally."),
            ),
        ),
        Section(
            "Deleting your stickers",
            listOf(
                Block.Para("Long-press a sticker in the library to select one or more, then tap Delete."),
                Block.Para("Uninstalling stickerboard removes its private files. Delete exported backups separately where you saved them. Other apps may still have copies of stickers you shared."),
            ),
        ),
        Section(
            "Children",
            listOf(
                Block.Para("stickerboard is not directed at children. It collects nothing from anyone, and it has no age-gated surface."),
            ),
        ),
        Section(
            "Changes to this notice",
            listOf(
                Block.Para("If a future version of stickerboard collects anything, this page changes in the same release that adds it, and the effective date at the top moves."),
            ),
        ),
        Section(
            "Contact",
            listOf(
                Block.Para("portalier.g@gmail.com"),
            ),
        ),
        Section("What Google Play shows", listOf(Block.Bullets(dataSafetyAnswers))),
    ),
)

internal fun PolicyDoc.toHtml(): String = buildString {
    append("<!DOCTYPE html>\n")
    append("<html lang=\"en\">\n")
    append("<head>\n")
    append("<meta charset=\"utf-8\">\n")
    append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
    append("<title>stickerboard privacy notice</title>\n")
    append("<style>\n")
    append("body{margin:1.5rem auto;max-width:40rem;padding:0 1rem;color:#111;background:#fff;line-height:1.5}\n")
    append("h1{font-size:1.5rem;font-weight:700}\n")
    append("h2{font-size:1.15rem;margin-top:1.75rem}\n")
    append(".effective,.canonical{color:#555}\n")
    append("ul{padding-left:1.25rem}\n")
    append("a{color:#06c}\n")
    append("</style>\n")
    append("</head>\n")
    append("<body>\n")
    append("<h1>stickerboard privacy notice</h1>\n")
    append("<p class=\"effective\">Effective ${effective.toString().escapeHtml()}</p>\n")
    sections.forEach { section ->
        append("<h2>${section.heading.escapeHtml()}</h2>\n")
        section.blocks.forEach { block ->
            when (block) {
                is Block.Para -> append(paraHtml(block.text))
                is Block.Bullets -> {
                    append("<ul>\n")
                    block.items.forEach { item ->
                        append("<li>${item.escapeHtml()}</li>\n")
                    }
                    append("</ul>\n")
                }
            }
        }
    }
    append("<p class=\"canonical\">Web copy: <a href=\"${webCopy.escapeHtml()}\">${webCopy.escapeHtml()}</a></p>\n")
    append("</body>\n")
    append("</html>\n")
}

private fun PolicyDoc.paraHtml(text: String): String {
    val escaped = text.escapeHtml()
    return if (text == contact) {
        "<p><a href=\"mailto:$escaped\">$escaped</a></p>\n"
    } else {
        "<p>$escaped</p>\n"
    }
}

/** Renders the Play answers and the optional SDK markers detected on the unit test classpath. */
internal fun PolicyDoc.toConsoleChecklist(classpath: ClassLoader): String = buildString {
    append("# Play Data safety\n\n")
    append(webCopy)
    append("\n\n## Answers\n\n")
    dataSafetyAnswers.forEach { append("- $it\n") }

    fun sdkList(heading: String, sdks: List<Sdk>, prefix: String = "") {
        append("\n## $heading\n\n")
        if (sdks.isEmpty()) append("- none\n")
        sdks.forEach { append("- $prefix${it.disclosure}\n") }
    }

    val (present, absent) = Sdk.entries.partition { it.isPresent(classpath) }
    append("\nThese checks cover only the listed SDK markers on the unit test classpath.\n")
    sdkList("SDK markers present", present)
    sdkList("SDK markers absent", absent, "not detected. ")
}

private fun String.escapeHtml(): String = buildString(length) {
    for (c in this@escapeHtml) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}

/**
 * The in-app privacy notice: a summary card of the short version up top, then every other
 * section folded under its heading. The back arrow calls [onClose]; Web copy opens the hosted policy.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacyScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val policy = stickerboardPolicy
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val noBrowser = stringResource(R.string.privacy_no_browser)
    val locale = LocalConfiguration.current.locales[0]
    val effective = remember(locale) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale).format(policy.effective)
    }
    // The first section is "The short version"; its bullets fill the summary card.
    val summary = policy.sections.first().blocks.filterIsInstance<Block.Bullets>().flatMap { it.items }
    val folded = policy.sections.drop(1)
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.privacy_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.privacy_back))
                    }
                },
                actions = {
                    TextButton(onClick = {
                        if (!openUrl(context, policy.webCopy)) {
                            scope.launch { snackbars.showSnackbar(noBrowser) }
                        }
                    }) {
                        Icon(
                            painterResource(R.drawable.ic_pv_open_in_new),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.privacy_web_copy))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp).fillMaxWidth(),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        stringResource(R.string.privacy_summary_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                    summary.forEach { item ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(item, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.privacy_effective, effective),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                folded.forEach { section ->
                    val open = section.heading in expanded
                    val turn by animateFloatAsState(if (open) 180f else 0f, label = "chevron")
                    val state = stringResource(if (open) R.string.privacy_expanded else R.string.privacy_collapsed)
                    Column(Modifier.animateContentSize()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .clickable(role = Role.Button) {
                                    expanded = if (open) expanded - section.heading else expanded + section.heading
                                }
                                .semantics { stateDescription = state },
                        ) {
                            Text(
                                section.heading,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                            )
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.rotate(turn),
                            )
                        }
                        if (open) {
                            Column(
                                Modifier.padding(bottom = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                section.blocks.forEach { block ->
                                    when (block) {
                                        is Block.Para -> Text(block.text, style = MaterialTheme.typography.bodyMedium)
                                        is Block.Bullets -> block.items.forEach { item ->
                                            Text("\u2022  $item", style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

internal fun openUrl(context: Context, url: String): Boolean =
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
