package id.ikuradachi.patches.crunchyroll.ui.spoiler

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.intOption
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import id.ikuradachi.patches.crunchyroll.shared.Constants.COMPATIBILITY_CRUNCHYROLL

private const val SPOILER_BLUR_HELPER_CLASS =
    "Lid/ikuradachi/onmitsu/extension/crunchyroll/SpoilerBlurHelper;"

@Suppress("unused")
val blurNextEpisodeThumbnailPatch = bytecodePatch(
    name = "Blur next episode thumbnail",
    description = "Blurs episode thumbnail cards on the watch screen and show episode lists to avoid spoilers.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_CRUNCHYROLL)
    category("UI")
    extendWith("extensions/extension.mpe")

    val blurRadiusDp = intOption(
        key = "blurRadiusDp",
        default = 16,
        title = "Blur radius (dp)",
        description = "Gaussian blur radius in dp applied to episode thumbnails (1-40).",
        validator = { it != null && it in 1..40 },
    )

    val unwatchedOnly = booleanOption(
        key = "unwatchedOnly",
        default = true,
        title = "Only blur unwatched episodes",
        description = "Skips blurring already-watched episodes and non-episode movie cards.",
    )

    val blurEpisodeList = booleanOption(
        key = "blurEpisodeList",
        default = true,
        title = "Blur show episode list",
        description = "Also blurs episode thumbnails in show and season episode lists.",
    )

    execute {
        val radiusDp = requireNotNull(blurRadiusDp.value?.takeIf { it in 1..40 }) {
            "Blur radius must be between 1 and 40 dp"
        }
        val onlyUnwatched = unwatchedOnly.value == true

        // 1. Set configured blur radius in SpoilerBlurHelper.getBlurRadiusDp().
        SpoilerBlurRadiusDpFingerprint.matchAll(1..1).single().method.addInstructions(
            0,
            """
                const/16 v0, 0x${radiusDp.toString(16)}
                return v0
            """.trimIndent(),
        )

        val watchedStatusType: String?
        val statusBaseType: String?
        if (onlyUnwatched) {
            val watchedStatusClass = AssetStatusWatchedClinitFingerprint.matchAll(1..1).single().originalClassDef
            watchedStatusType = watchedStatusClass.type
            statusBaseType = requireNotNull(watchedStatusClass.superclass) {
                "AssetStatusUiModel.Watched is missing superclass"
            }
        } else {
            watchedStatusType = null
            statusBaseType = null
        }

        fun buildApplyBlurSmali(loadThumbnailIntoV0: String, assetModelType: String): String {
            if (!onlyUnwatched) {
                return """
                    $loadThumbnailIntoV0
                    const/4 v1, 0x1
                    invoke-static {v0, v1}, $SPOILER_BLUR_HELPER_CLASS->applyBlur(Landroid/widget/ImageView;Z)V
                """.trimIndent()
            }

            val assetModelClass = Fingerprint(
                definingClass = assetModelType,
                name = "toString",
                returnType = "Ljava/lang/String;",
                parameters = listOf(),
            ).matchAll(1..1).single().originalClassDef

            val playableAssetField = assetModelClass.instanceFields.single {
                it.type == "Lcom/ellation/crunchyroll/model/PlayableAsset;"
            }
            val statusField = assetModelClass.instanceFields.single {
                it.type == statusBaseType
            }
            val playheadsMapField = assetModelClass.instanceFields.single {
                it.type == "Ljava/util/Map;"
            }
            val playableAssetRef =
                "${playableAssetField.definingClass}->${playableAssetField.name}:${playableAssetField.type}"
            val statusRef =
                "${statusField.definingClass}->${statusField.name}:${statusField.type}"
            val playheadsMapRef =
                "${playheadsMapField.definingClass}->${playheadsMapField.name}:${playheadsMapField.type}"

            return """
                $loadThumbnailIntoV0
                const/4 v1, 0x0
                iget-object v2, p2, $playableAssetRef
                instance-of v3, v2, Lcom/ellation/crunchyroll/model/Episode;
                if-eqz v3, :apply_blur
                iget-object v3, p2, $statusRef
                instance-of v3, v3, $watchedStatusType
                if-nez v3, :apply_blur
                const/4 v1, 0x1
                iget-object v3, p2, $playheadsMapRef
                if-eqz v3, :apply_blur
                invoke-virtual {v2}, Lcom/ellation/crunchyroll/model/PlayableAsset;->getId()Ljava/lang/String;
                move-result-object v2
                invoke-interface {v3, v2}, Ljava/util/Map;->get(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v2
                instance-of v3, v2, Lcom/ellation/crunchyroll/api/etp/content/model/Playhead;
                if-eqz v3, :apply_blur
                check-cast v2, Lcom/ellation/crunchyroll/api/etp/content/model/Playhead;
                invoke-virtual {v2}, Lcom/ellation/crunchyroll/api/etp/content/model/Playhead;->isCompleted()Z
                move-result v2
                if-eqz v2, :apply_blur
                const/4 v1, 0x0
                :apply_blur
                invoke-static {v0, v1}, $SPOILER_BLUR_HELPER_CLASS->applyBlur(Landroid/widget/ImageView;Z)V
            """.trimIndent()
        }

        // 2. Resolve view-binding and thumbnail ImageView fields from PlayableAssetCardView.r1(List).
        val thumbMatch = PlayableAssetCardBindThumbnailsFingerprint.matchAll(1..1).single()
        val thumbnailFieldMatch = thumbMatch.instructionMatches[2]
        val thumbnailFieldRef = thumbnailFieldMatch.getFieldAccessed() as FieldReference
        val thumbInstructions = thumbMatch.originalMethod.implementation!!.instructions.toList()
        val bindingFieldRef = (thumbnailFieldMatch.index - 1 downTo 0)
            .firstNotNullOfOrNull { idx ->
                val instr = thumbInstructions[idx]
                if (instr.opcode != Opcode.IGET_OBJECT) return@firstNotNullOfOrNull null
                val ref = (instr as ReferenceInstruction).reference as? FieldReference
                    ?: return@firstNotNullOfOrNull null
                if (ref.definingClass == thumbMatch.originalClassDef.type &&
                    ref.type == thumbnailFieldRef.definingClass
                ) {
                    ref
                } else {
                    null
                }
            }
            ?: error("Failed to resolve view binding field in PlayableAssetCardView")

        // 3. Apply blur state in PlayableAssetCardView.f5(listener, assetModel).
        val bindMatch = PlayableAssetCardBindAssetFingerprint.matchAll(1..1).single()
        val bindImpl = requireNotNull(bindMatch.method.implementation) {
            "Missing implementation for PlayableAssetCardView bind method"
        }
        check(bindImpl.registerCount >= 7) {
            "Unexpected register count in PlayableAssetCardView bind method: ${bindImpl.registerCount}"
        }
        val p0Reg = bindImpl.registerCount - 3
        val p2Reg = bindImpl.registerCount - 1
        check(p0Reg in 0..15 && p2Reg in 0..15) {
            "Parameter registers out of range in PlayableAssetCardView bind method: p0=v$p0Reg, p2=v$p2Reg"
        }

        val bindInstructions = bindImpl.instructions
        val insertIdx = bindMatch.instructionMatches[1].index + 2
        check(insertIdx < bindInstructions.size && bindInstructions[insertIdx - 1].opcode == Opcode.INVOKE_STATIC) {
            "Unexpected instruction layout after listener null-check in PlayableAssetCardView bind method"
        }
        check(bindInstructions[insertIdx].location.labels.isEmpty()) {
            "Unexpected branch labels at injection point in PlayableAssetCardView bind method"
        }

        val bindingRef = "${bindingFieldRef.definingClass}->${bindingFieldRef.name}:${bindingFieldRef.type}"
        val thumbnailRef = "${thumbnailFieldRef.definingClass}->${thumbnailFieldRef.name}:${thumbnailFieldRef.type}"
        val watchCardAssetModelType = bindMatch.originalMethod.parameterTypes[1].toString()

        bindMatch.method.addInstructions(
            insertIdx,
            buildApplyBlurSmali(
                loadThumbnailIntoV0 = "iget-object v0, p0, $bindingRef\niget-object v0, v0, $thumbnailRef",
                assetModelType = watchCardAssetModelType,
            ),
        )

        // 4. Optional: Apply blur state in Show Page PlayableAssetItemView.Ua(listener, assetUiModel).
        if (blurEpisodeList.value == true) {
            val showBindMatch = ShowPageAssetCardBindAssetFingerprint.matchAll(1..1).single()
            val showBindImpl = requireNotNull(showBindMatch.method.implementation) {
                "Missing implementation for PlayableAssetItemView bind method"
            }
            check(showBindImpl.registerCount >= 7) {
                "Unexpected register count in PlayableAssetItemView bind method: ${showBindImpl.registerCount}"
            }
            val showP0Reg = showBindImpl.registerCount - 3
            val showP2Reg = showBindImpl.registerCount - 1
            check(showP0Reg in 0..15 && showP2Reg in 0..15) {
                "Parameter registers out of range in PlayableAssetItemView bind method: p0=v$showP0Reg, p2=v$showP2Reg"
            }

            val showInstructions = showBindImpl.instructions
            val showInsertIdx = showBindMatch.instructionMatches[0].index + 2
            check(showInsertIdx < showInstructions.size && showInstructions[showInsertIdx - 1].opcode == Opcode.INVOKE_STATIC) {
                "Unexpected instruction layout after listener null-check in PlayableAssetItemView bind method"
            }
            check(showInstructions[showInsertIdx].location.labels.isEmpty()) {
                "Unexpected branch labels at injection point in PlayableAssetItemView bind method"
            }

            val showCardClass = showBindMatch.originalClassDef
            val hasGetThumbnail = showCardClass.directMethods.any {
                it.name == "getThumbnail" &&
                    it.returnType == "Landroid/widget/ImageView;" &&
                    it.parameterTypes.isEmpty()
            }
            check(hasGetThumbnail) {
                "Expected private getThumbnail()ImageView in ${showCardClass.type}"
            }

            val showAssetModelType = showBindMatch.originalMethod.parameterTypes[1].toString()
            showBindMatch.method.addInstructions(
                showInsertIdx,
                buildApplyBlurSmali(
                    loadThumbnailIntoV0 = "invoke-direct {p0}, ${showCardClass.type}->getThumbnail()Landroid/widget/ImageView;\nmove-result-object v0",
                    assetModelType = showAssetModelType,
                ),
            )
        }

        // 5. API 26-30 software blur fallback in CardDrawableImageViewTarget.onResourceReady.
        val targetMatch = CardDrawableImageViewTargetOnResourceReadyFingerprint.matchAll(1..1).single()
        val targetImpl = requireNotNull(targetMatch.method.implementation) {
            "Missing implementation for CardDrawableImageViewTarget.onResourceReady"
        }
        val targetInstructions = targetImpl.instructions
        val setScaleTypeIdx = targetMatch.instructionMatches[1].index
        val imageViewReg = (targetInstructions[setScaleTypeIdx] as FiveRegisterInstruction).registerC
        val p1Reg = targetImpl.registerCount - 2
        check(imageViewReg in 0..15 && p1Reg in 0..15) {
            "Registers out of range in CardDrawableImageViewTarget.onResourceReady: img=v$imageViewReg, p1=v$p1Reg"
        }

        targetMatch.method.addInstructions(
            setScaleTypeIdx + 1,
            """
                invoke-static {v$imageViewReg, p1}, $SPOILER_BLUR_HELPER_CLASS->maybeBlurDrawable(Landroid/widget/ImageView;Landroid/graphics/drawable/Drawable;)Landroid/graphics/drawable/Drawable;
                move-result-object p1
            """.trimIndent(),
        )
    }
}
