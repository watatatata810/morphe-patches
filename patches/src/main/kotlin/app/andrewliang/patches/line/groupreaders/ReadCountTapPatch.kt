package app.andrewliang.patches.line.groupreaders

import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val TAP_EXTENSION = "Lapp/andrewliang/extension/ReadCountTap;"
private const val CHAT_HISTORY_ACTIVITY =
    "Ljp/naver/line/android/activity/chathistory/ChatHistoryActivity;"

/**
 * The chat list adapter's `onBindViewHolder`, where LINE works out the "Read N" of each row. It
 * formats the label with `Resources.getString(int, Object...)` and gets the count from an interface
 * call `(J)I` that takes the row's message id. That call is the one place where a row and its exact
 * message id meet.
 */
internal object ChatRowBindFingerprint : Fingerprint(
    name = "onBindViewHolder",
    returnType = "V",
    parameters = listOf("L", "I"),
    filters = listOf(
        methodCall(
            definingClass = "Landroid/content/res/Resources;",
            name = "getString",
            parameters = listOf("I", "[Ljava/lang/Object;"),
        ),
    ),
    custom = { method, _ -> method.readCountCallIndex() >= 0 },
)

private fun isReadCountCall(instruction: Instruction): Boolean {
    if (instruction.opcode != Opcode.INVOKE_INTERFACE) return false
    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    return reference.returnType == "I" && reference.parameterTypes.map { it.toString() } == listOf("J")
}

/** The index of the only `(J)I` interface call in the method, or -1. */
private fun Method.readCountCallIndex(): Int {
    val instructions = implementation?.instructions?.toList() ?: return -1
    val indices = instructions.indices.filter { isReadCountCall(instructions[it]) }
    return indices.singleOrNull() ?: -1
}

/** The register of `this` (the parameters are the last registers). */
private fun MutableMethod.thisRegister(): Int {
    val registerCount = implementation?.registerCount
        ?: throw PatchException("readcounttap: $definingClass->$name has no body")
    return registerCount - 1 - parameterTypes.sumOf { if (it.toString() == "J" || it.toString() == "D") 2L else 1L }.toInt()
}

@Suppress("unused")
val readCountTapPatch = bytecodePatch(
    name = "[Chat] Tap read count to show readers",
    description = "Tapping \"Read N\" under your message in a group opens the \"Read by\" list " +
        "of \"Show who read messages\".",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(showReadersPatch)

    execute {
        // Pair each row view with the message it shows: the ViewHolder at the head of
        // onBindViewHolder, and the message id just before LINE's read count call. The id is read
        // off the call's own operands, so no register is chosen here.
        ChatRowBindFingerprint.method.apply {
            val readCountIndex = readCountCallIndex()
            val call = getInstruction(readCountIndex) as FiveRegisterInstruction
            val (low, high) = call.registerD to call.registerE
            if (call.registerCount != 3 || high != low + 1) {
                throw PatchException("readcounttap: unexpected operands of the read count call in $definingClass")
            }
            addInstructions(readCountIndex, "invoke-static/range { v$low .. v$high }, $TAP_EXTENSION->onRowMessage(J)V")
            val holder = thisRegister() + 1
            addInstructions(0, "invoke-static/range { v$holder .. v$holder }, $TAP_EXTENSION->onRowBind(Ljava/lang/Object;)V")
        }

        val onCreate = mutableClassDefBy(CHAT_HISTORY_ACTIVITY).methods.single { method ->
            method.name == "onCreate" &&
                method.parameterTypes.map { it.toString() } == listOf("Landroid/os/Bundle;")
        }
        val activity = onCreate.thisRegister()
        onCreate.addInstructions(0, "invoke-static/range { v$activity .. v$activity }, $TAP_EXTENSION->attach(Landroid/app/Activity;)V")
    }
}
