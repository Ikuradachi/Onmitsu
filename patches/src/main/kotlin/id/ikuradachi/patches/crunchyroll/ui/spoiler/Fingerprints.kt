package id.ikuradachi.patches.crunchyroll.ui.spoiler

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.resource.ResourceType
import app.morphe.patcher.resourceLiteral
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags

object PlayableAssetCardViewConstructorFingerprint : Fingerprint(
    name = "<init>",
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.CONSTRUCTOR),
    parameters = listOf("Landroid/content/Context;", "L", "L"),
    filters = listOf(
        resourceLiteral(ResourceType.LAYOUT, "layout_playable_asset_card"),
        resourceLiteral(ResourceType.ID, "thumbnail"),
    ),
)

object PlayableAssetCardBindThumbnailsFingerprint : Fingerprint(
    classFingerprint = PlayableAssetCardViewConstructorFingerprint,
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf("Ljava/util/List;"),
    filters = listOf(
        string("thumbnails"),
        fieldAccess(definingClass = "Lcom/ellation/crunchyroll/ui/ImageUtil;", name = "INSTANCE"),
        fieldAccess(type = "Landroid/widget/ImageView;"),
    ),
)

object PlayableAssetCardBindAssetFingerprint : Fingerprint(
    classFingerprint = PlayableAssetCardViewConstructorFingerprint,
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf("L", "L"),
    filters = listOf(
        string("asset"),
        string("listener"),
        methodCall(definingClass = "Landroidx/compose/ui/platform/ComposeView;", name = "setContent"),
    ),
)

object ShowPageAssetCardViewConstructorFingerprint : Fingerprint(
    name = "<init>",
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.CONSTRUCTOR),
    parameters = listOf("Landroid/content/Context;", "L", "L", "L", "L", "L", "L"),
    filters = listOf(
        resourceLiteral(ResourceType.ID, "show_page_asset_card_thumbnail"),
        resourceLiteral(ResourceType.LAYOUT, "layout_show_page_asset_card"),
    ),
)

object ShowPageAssetCardBindAssetFingerprint : Fingerprint(
    classFingerprint = ShowPageAssetCardViewConstructorFingerprint,
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf("L", "L"),
    filters = listOf(
        string("listener"),
        methodCall(definingClass = "Landroidx/compose/ui/platform/ComposeView;", name = "setContent"),
        methodCall(definingClass = "Landroid/view/View;", name = "setOnContextClickListener"),
    ),
)

object AssetStatusWatchedClinitFingerprint : Fingerprint(
    name = "<clinit>",
    returnType = "V",
    accessFlags = listOf(AccessFlags.STATIC, AccessFlags.CONSTRUCTOR),
    parameters = listOf(),
    filters = listOf(
        resourceLiteral(ResourceType.DRAWABLE, "ic_replay"),
        resourceLiteral(ResourceType.STRING, "watched"),
    ),
)

object CardDrawableImageViewTargetOnResourceReadyFingerprint : Fingerprint(
    definingClass = "Lcom/ellation/crunchyroll/ui/CardDrawableImageViewTarget;",
    name = "onResourceReady",
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf("Landroid/graphics/drawable/Drawable;", "L"),
    filters = listOf(
        string("resource"),
        methodCall(definingClass = "Landroid/widget/ImageView;", name = "setScaleType"),
    ),
)

object SpoilerBlurRadiusDpFingerprint : Fingerprint(
    definingClass = "Lid/ikuradachi/onmitsu/extension/crunchyroll/SpoilerBlurHelper;",
    name = "getBlurRadiusDp",
    returnType = "I",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    parameters = listOf(),
)
