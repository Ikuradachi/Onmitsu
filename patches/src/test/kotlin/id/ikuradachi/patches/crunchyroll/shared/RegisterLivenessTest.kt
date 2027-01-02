package id.ikuradachi.patches.crunchyroll.shared

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegisterLivenessTest {

    private val testField = ImmutableFieldReference(
        "LTest;",
        "f",
        "Ljava/lang/Object;",
    )

    @Test
    fun registerReadInCatchHandlerIsLiveInsideTry() {
        val impl = MutableMethodImplementation(4)
        val tryStart = impl.newLabelForIndex(0)
        // 0: const/4 v0, 0x0
        impl.addInstruction(BuilderInstruction11n(Opcode.CONST_4, 0, 0))
        // 1: iget-object v1, v2, LTest;->f:Ljava/lang/Object; (may throw)
        impl.addInstruction(BuilderInstruction22c(Opcode.IGET_OBJECT, 1, 2, testField))
        val tryEnd = impl.newLabelForIndex(2)
        // 2: return-void
        impl.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        // 3: move-exception v3 (handler)
        val handler = impl.newLabelForIndex(3)
        impl.addInstruction(BuilderInstruction11x(Opcode.MOVE_EXCEPTION, 3))
        // 4: return v0 (reads v0 only on exception path)
        impl.addInstruction(BuilderInstruction11x(Opcode.RETURN, 0))
        impl.addCatch(ImmutableTypeReference("Ljava/lang/Exception;"), tryStart, tryEnd, handler)

        val liveInsideTry = computeLiveInRegisters(impl, 1)
        assertTrue(0 in liveInsideTry)
        assertEquals(1, findFreeLowRegister(impl, 1, localRegisterLimit = 3))
    }

    @Test
    fun registerOverwrittenByThrowingInstructionStaysLiveForCatchHandler() {
        val impl = MutableMethodImplementation(3)
        val tryStart = impl.newLabelForIndex(0)
        // 0: iget-object v0, v1, LTest;->f:Ljava/lang/Object; (overwrites v0, may throw before commit)
        impl.addInstruction(BuilderInstruction22c(Opcode.IGET_OBJECT, 0, 1, testField))
        val tryEnd = impl.newLabelForIndex(1)
        // 1: return-void
        impl.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        // 2: return v0 (reads pre-exception v0)
        val handler = impl.newLabelForIndex(2)
        impl.addInstruction(BuilderInstruction11x(Opcode.RETURN, 0))
        impl.addCatch(ImmutableTypeReference("Ljava/lang/Exception;"), tryStart, tryEnd, handler)

        assertTrue(0 in computeLiveInRegisters(impl, 0))
    }

    @Test
    fun catchHandlerDoesNotPolluteInstructionsOutsideTry() {
        val impl = MutableMethodImplementation(4)
        // 0: const/4 v1, 0x0 (outside try; v0 not read before return-void if we jump here)
        impl.addInstruction(BuilderInstruction11n(Opcode.CONST_4, 1, 0))
        val tryStart = impl.newLabelForIndex(1)
        // 1: const/4 v0, 0x1
        impl.addInstruction(BuilderInstruction11n(Opcode.CONST_4, 0, 1))
        val tryEnd = impl.newLabelForIndex(2)
        // 2: return-void (outside try)
        impl.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        // 3: return v2 (handler reads v2 only)
        val handler = impl.newLabelForIndex(3)
        impl.addInstruction(BuilderInstruction11x(Opcode.RETURN, 2))
        impl.addCatch(ImmutableTypeReference("Ljava/lang/Exception;"), tryStart, tryEnd, handler)

        assertFalse(2 in computeLiveInRegisters(impl, 2))
        assertTrue(2 in computeLiveInRegisters(impl, 1))
        assertFalse(3 in computeLiveInRegisters(impl, 1))
        assertEquals(0, findFreeLowRegister(impl, 1, localRegisterLimit = 4))
    }
}
