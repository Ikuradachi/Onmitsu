package id.ikuradachi.patches.crunchyroll.player.lock

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import id.ikuradachi.patches.crunchyroll.player.controls.ControlsVisibilityViewModelConstructorFingerprint
import id.ikuradachi.patches.crunchyroll.shared.Constants.COMPATIBILITY_CRUNCHYROLL
import id.ikuradachi.patches.crunchyroll.shared.findFreeLowRegister

private const val SCREEN_LOCK_HELPER_CLASS =
    "Lid/ikuradachi/onmitsu/extension/crunchyroll/ScreenLockHelper;"
private const val INTERNAL_PLAYER_VIEW_CLASS =
    "Lcom/crunchyroll/player/presentation/playerview/InternalPlayerViewLayout;"
private const val FLAG_LOCK_BUTTON = 1
private const val FLAG_ORIENTATION_LOCK_WHILE_LOCKED = 1 shl 1
private const val FLAG_ALWAYS_LOCK_ORIENTATION = 1 shl 2

private fun hasInvokeInterface(method: Method): Boolean =
    method.implementation?.instructions?.any { it.opcode == Opcode.INVOKE_INTERFACE } == true

private fun hasFieldSget(method: Method, fieldName: String): Boolean =
    method.implementation?.instructions?.any { instr ->
        instr.opcode == Opcode.SGET_OBJECT &&
            ((instr as? ReferenceInstruction)?.reference as? FieldReference)?.name == fieldName
    } == true

@Suppress("unused")
val screenLockPatch = bytecodePatch(
    name = "Screen & orientation lock",
    description = "Adds a screen lock toggle to the player toolbar and locks orientation against accidental rotation.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_CRUNCHYROLL)
    category("Player")
    extendWith("extensions/extension.mpe")

    val enableScreenLockButton = booleanOption(
        key = "enableScreenLockButton",
        default = true,
        title = "Add screen lock button",
        description = "Adds a lock icon to the player toolbar that blocks touch input until unlocked via the floating Unlock pill.",
    )
    val lockOrientationWhileScreenLocked = booleanOption(
        key = "lockOrientationWhileScreenLocked",
        default = true,
        title = "Lock orientation while screen is locked",
        description = "Prevents device rotation from exiting or entering fullscreen while the player screen is locked.",
    )
    val alwaysLockRotationFullscreen = booleanOption(
        key = "alwaysLockRotationFullscreen",
        default = false,
        title = "Always ignore rotation fullscreen changes",
        description = "Prevents device rotation from automatically toggling fullscreen even when the screen is unlocked.",
    )

    execute {
        var optionsMask = 0
        if (enableScreenLockButton.value == true) optionsMask = optionsMask or FLAG_LOCK_BUTTON
        if (lockOrientationWhileScreenLocked.value == true) {
            optionsMask = optionsMask or FLAG_ORIENTATION_LOCK_WHILE_LOCKED
        }
        if (alwaysLockRotationFullscreen.value == true) {
            optionsMask = optionsMask or FLAG_ALWAYS_LOCK_ORIENTATION
        }

        val maskMethod = ScreenLockHelperMaskFingerprint.matchAll(1..1).single().method
        check(maskMethod.implementation!!.registerCount >= 1) {
            "Insufficient registers in ScreenLockHelper.getOptionsMask"
        }
        maskMethod.addInstructions(
            0,
            """
                const/4 v0, 0x${optionsMask.toString(16)}
                return v0
            """.trimIndent(),
        )

        if (optionsMask == 0) return@execute

        // 1. Guard u10.i0.onConfigurationChanged against unwanted rotation fullscreen transitions.
        if ((optionsMask and (FLAG_ORIENTATION_LOCK_WHILE_LOCKED or FLAG_ALWAYS_LOCK_ORIENTATION)) != 0) {
            val configMatch = PlayerOrientationConfigChangeFingerprint.matchAll(1..1).single()
            val configMethod = configMatch.method
            val configImpl = configMethod.implementation!!
            check(configImpl.registerCount >= 7) {
                "Unexpected register count in u10.i0.onConfigurationChanged: ${configImpl.registerCount}"
            }
            val instructions = configImpl.instructions
            val firstToggledIdx = configMatch.instructionMatches[0].index
            val minimizedIdx = configMatch.instructionMatches[2].index

            val firstIfNezIdx = (0 until firstToggledIdx).firstOrNull { i ->
                instructions[i].opcode == Opcode.IF_NEZ
            } ?: error("Missing initial IF_NEZ in u10.i0.onConfigurationChanged")

            val postRotationInvokeIdx = (minimizedIdx + 1 until instructions.size).firstOrNull { i ->
                instructions[i].opcode == Opcode.INVOKE_INTERFACE
            } ?: error("Missing post-branch INVOKE_INTERFACE in u10.i0.onConfigurationChanged")

            val postRotationInstr = instructions[postRotationInvokeIdx]
            val scratchReg = findFreeLowRegister(instructions, firstIfNezIdx, configImpl.registerCount - 2)
            configMethod.addInstructionsWithLabels(
                firstIfNezIdx,
                """
                    invoke-static {}, $SCREEN_LOCK_HELPER_CLASS->shouldBlockRotationFullscreenChange()Z
                    move-result v$scratchReg
                    if-nez v$scratchReg, :skip_rotation
                """.trimIndent(),
                ExternalLabel("skip_rotation", postRotationInstr),
            )
        }

        // 2. Attach toolbar lock button + intercept touch dispatch on InternalPlayerViewLayout.
        if ((optionsMask and FLAG_LOCK_BUTTON) != 0) {
            val toolbarMatch = PlayerToolbarInitFingerprint.matchAll(1..1).single()
            val toolbarMethod = toolbarMatch.method
            val toolbarInstructions = toolbarMethod.implementation!!.instructions
            val returnVoidIdx = toolbarInstructions.indexOfFirst { it.opcode == Opcode.RETURN_VOID }
            check(returnVoidIdx > 0) {
                "Failed to locate RETURN_VOID in PlayerToolbar.<init>"
            }
            toolbarMethod.addInstructions(
                returnVoidIdx,
                "invoke-static {p0}, $SCREEN_LOCK_HELPER_CLASS->attachToolbarButton(Landroid/view/ViewGroup;)V",
            )

            val dispatchMatch = InternalPlayerDispatchTouchFingerprint.matchAll(1..1).single()
            val dispatchMethod = dispatchMatch.method
            val dispatchImpl = dispatchMethod.implementation!!
            check(dispatchImpl.registerCount >= 3) {
                "Unexpected register count in InternalPlayerViewLayout.dispatchTouchEvent: ${dispatchImpl.registerCount}"
            }
            val firstInstr = dispatchImpl.instructions.first()
            check(firstInstr.location.labels.isEmpty()) {
                "Unexpected branch label on first instruction of InternalPlayerViewLayout.dispatchTouchEvent"
            }

            dispatchMethod.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p0, p1}, $SCREEN_LOCK_HELPER_CLASS->handleDispatchTouchEvent(Landroid/view/ViewGroup;Landroid/view/MotionEvent;)Z
                    move-result v0
                    if-eqz v0, :dispatch_normal
                    const/4 v0, 0x1
                    return v0
                """.trimIndent(),
                ExternalLabel("dispatch_normal", firstInstr),
            )

            // Wire ScreenLockHelper.setPlayerControlsVisible to ControlsVisibilityViewModel hide/show.
            val getVmMatch = InternalPlayerGetControlsVisibilityVmFingerprint.matchAll(1..1).single()
            val getVmMethod = getVmMatch.originalMethod
            val vmClassDef = ControlsVisibilityViewModelConstructorFingerprint.matchAll(1..1).single().originalClassDef
            check(vmClassDef.type == getVmMethod.returnType) {
                "ControlsVisibilityViewModel type mismatch: ${vmClassDef.type} != ${getVmMethod.returnType}"
            }

            val candidates = vmClassDef.methods.filter { m ->
                m.accessFlags and AccessFlags.PUBLIC.value != 0 &&
                    m.accessFlags and AccessFlags.FINAL.value != 0 &&
                    m.returnType == "V" &&
                    m.parameterTypes.isEmpty() &&
                    m.implementation != null
            }
            val hideMethod = candidates.single { hasInvokeInterface(it) && hasFieldSget(it, "HIDDEN") }
            val showMethod = candidates.single {
                hasInvokeInterface(it) && hasFieldSget(it, "SHOWN") && !hasFieldSget(it, "FORCE_SHOWN")
            }

            val helperName = "onmitsuSetControlsVisible"
            check(dispatchMatch.classDef.methods.none { it.name == helperName }) {
                "$helperName already exists on $INTERNAL_PLAYER_VIEW_CLASS"
            }
            val helperMethod = MutableMethod(
                ImmutableMethod(
                    dispatchMatch.classDef.type,
                    helperName,
                    listOf(ImmutableMethodParameter("Z", emptySet(), null)),
                    "V",
                    AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                    emptySet(),
                    emptySet(),
                    MutableMethodImplementation(3),
                ),
            )
            helperMethod.addInstructions(
                0,
                """
                    invoke-direct {p0}, ${getVmMethod.definingClass}->${getVmMethod.name}()${getVmMethod.returnType}
                    move-result-object v0
                    if-eqz v0, :done
                    if-eqz p1, :hide
                    invoke-virtual {v0}, ${vmClassDef.type}->${showMethod.name}()V
                    return-void
                    :hide
                    invoke-virtual {v0}, ${vmClassDef.type}->${hideMethod.name}()V
                    :done
                    return-void
                """.trimIndent(),
            )
            dispatchMatch.classDef.methods.add(helperMethod)

            val setVisibleMethod = ScreenLockHelperSetControlsVisibleFingerprint.matchAll(1..1).single().method
            val setVisibleRegs = setVisibleMethod.implementation!!.registerCount
            check(setVisibleRegs in 3..16) {
                "Unexpected register count in ScreenLockHelper.setPlayerControlsVisible: $setVisibleRegs"
            }
            setVisibleMethod.addInstructions(
                0,
                """
                    instance-of v0, p0, $INTERNAL_PLAYER_VIEW_CLASS
                    if-eqz v0, :done
                    check-cast p0, $INTERNAL_PLAYER_VIEW_CLASS
                    invoke-virtual {p0, p1}, $INTERNAL_PLAYER_VIEW_CLASS->$helperName(Z)V
                    :done
                    return-void
                """.trimIndent(),
            )
        }
    }
}
