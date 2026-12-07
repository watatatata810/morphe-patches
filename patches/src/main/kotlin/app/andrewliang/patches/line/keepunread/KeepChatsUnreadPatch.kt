package app.andrewliang.patches.line.keepunread

import app.andrewliang.patches.line.shared.lineSettingsExtensionPatch
import app.andrewliang.patches.line.shared.markLineSettingIncluded
import app.andrewliang.patches.shared.Constants.COMPATIBILITY_LINE
import app.andrewliang.util.findFreeRegister
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val EXTENSION = "Lapp/andrewliang/extension/UnreadOverride;"
private const val CHAT_HISTORY_ACTIVITY =
    "Ljp/naver/line/android/activity/chathistory/ChatHistoryActivity;"
private const val TALK_SERVICE_CLIENT = "Ljp/naver/line/android/thrift/client/TalkServiceClient;"

/** Whether this instruction writes [register] (also as the high half of a wide pair). */
private fun Instruction.writes(register: Int): Boolean {
    if (this !is OneRegisterInstruction || !opcode.setsRegister()) return false
    return registerA == register || (opcode.setsWideRegister() && registerA + 1 == register)
}

/** The register of `this` in a non-static method: the parameters are the last registers. */
private fun MutableMethod.thisRegister(): Int {
    val registerCount = implementation?.registerCount
        ?: throw PatchException("keepunread: $definingClass->$name has no body")
    val parameterRegisters = (if (AccessFlags.STATIC.isSet(accessFlags)) 0 else 1) +
        parameterTypes.sumOf { if (it.toString() == "J" || it.toString() == "D") 2L else 1L }.toInt()
    return registerCount - parameterRegisters
}

@Suppress("unused")
val keepChatsUnreadPatch = bytecodePatch(
    name = "[Chat] Keep chats unread",
    description = "When you open a chat, LINE does not mark it read or send a read receipt. " +
        "\"Mark as read\" still works, and so does replying: sending a message or a reaction reads " +
        "the chat. A button on the chat screen lets one chat read as normal until you close it.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_LINE)

    dependsOn(lineSettingsExtensionPatch)

    // ReadWorkerFingerprint resolves the read worker, which identifies the read-manager class.
    // Opening a chat and "Mark as read" both reach that worker, but only opening goes through the
    // sibling wrapper b(String chatId, String messageId), whose only caller is the auto-read-on-view
    // subscriber. The extension decides whether to skip that wrapper: from the switch, unless the
    // chat button overrides it. While it skips, it keeps the wrapper and the message id, so that
    // the button can replay the read through LINE's own code.
    execute {
        val readManager = mutableClassDefBy(ReadWorkerFingerprint.method.definingClass)
        val openReadWrapper = readManager.methods.single { method ->
            method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } ==
                listOf("Ljava/lang/String;", "Ljava/lang/String;")
        }

        // The block names p0 to p2, so the result register must not be one of them.
        val thisRegister = openReadWrapper.thisRegister()
        val resultRegister = try {
            openReadWrapper.findFreeRegister(0, listOf(thisRegister, thisRegister + 1, thisRegister + 2))
        } catch (exception: IllegalArgumentException) {
            throw PatchException("keepunread: no free register at the head of the read wrapper", exception)
        }
        openReadWrapper.addInstructionsWithLabels(
            0,
            """
                invoke-static/range { p0 .. p2 }, $EXTENSION->shouldSkip(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Z
                move-result v$resultRegister
                if-eqz v$resultRegister, :stock
                return-void
            """,
            ExternalLabel("stock", openReadWrapper.getInstruction(0)),
        )

        // Sending a reaction reads the chat, as sending a message does. LINE's send task reads up to
        // the newest message when the chat is on the screen, a path that never meets the gate
        // above. Reacting has no such step, so the extension repeats that read after the react
        // call, through the read manager that the constructor hands it. It picks a(String)J and
        // d(J, String, Z)V by shape, so each shape must be unique.
        for ((returnType, parameters) in listOf(
            "J" to listOf("Ljava/lang/String;"),
            "V" to listOf("J", "Ljava/lang/String;", "Z"),
        )) {
            val count = readManager.methods.count { method ->
                method.returnType == returnType &&
                    method.parameterTypes.map { it.toString() } == parameters
            }
            if (count != 1) {
                throw PatchException(
                    "keepunread: ${readManager.type} has $count ($parameters)$returnType methods, expected 1",
                )
            }
        }

        val readManagerCtor = readManager.methods.singleOrNull { it.name == "<init>" }
            ?: throw PatchException("keepunread: ${readManager.type} has no single constructor")
        val ctorThis = readManagerCtor.thisRegister()
        val ctorInstructions = readManagerCtor.implementation!!.instructions.toList()
        if (ctorInstructions.any { it.writes(ctorThis) }) {
            throw PatchException("keepunread: ${readManager.type}.<init> reuses the `this` register")
        }
        val ctorReturn = ctorInstructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
        if (ctorReturn < 0 || ctorInstructions.count { it.opcode == Opcode.RETURN_VOID } != 1) {
            throw PatchException("keepunread: ${readManager.type}.<init> has no single return-void")
        }
        readManagerCtor.addInstructions(
            ctorReturn,
            "invoke-static/range { v$ctorThis .. v$ctorThis }, $EXTENSION->setReadManager(Ljava/lang/Object;)V",
        )

        // The reaction coroutine calls TalkServiceClient twice: with a ReactRequest to react, and
        // with a CancelReactionRequest to take a reaction back. Only the first reads the chat.
        val reactRequest = ReactRequestToStringFingerprint.method.definingClass
        val reactionMatches = Fingerprint(
            name = "invokeSuspend",
            filters = listOf(
                methodCall(definingClass = TALK_SERVICE_CLIENT, parameters = listOf(reactRequest)),
            ),
        ).matchAll()
        val reactionMatch = reactionMatches.singleOrNull() ?: throw PatchException(
            "keepunread: ${reactionMatches.size} methods send a $reactRequest, expected 1",
        )
        val reactionMethod = reactionMatch.method
        val reactionInstructions = reactionMethod.implementation!!.instructions.toList()
        val reactCall = reactionMatch.instructionMatches[0].index
        if (reactionInstructions.getOrNull(reactCall + 1)?.opcode != Opcode.MOVE_RESULT_OBJECT) {
            throw PatchException("keepunread: no move-result-object after the react call")
        }
        val reactInjectIndex = reactCall + 2

        // The chat id comes from the message that the coroutine loaded before it reacted. The
        // message class has a sentinel `sget-object X.C:LX;` in the method, and the method reads a
        // String field of it. (The coroutine marker `COROUTINE_SUSPENDED` is also read as its own
        // type, but no String field of it is read.) Its chat id field is the one that its own
        // toString prints after ", chatId=".
        val stringFieldOwners = reactionInstructions.mapNotNull { instruction ->
            if (instruction.opcode != Opcode.IGET_OBJECT) return@mapNotNull null
            ((instruction as ReferenceInstruction).reference as FieldReference)
                .takeIf { it.type == "Ljava/lang/String;" }?.definingClass
        }.toSet()
        val messageClass = reactionInstructions.firstNotNullOfOrNull { instruction ->
            if (instruction.opcode != Opcode.SGET_OBJECT) return@firstNotNullOfOrNull null
            val field = (instruction as ReferenceInstruction).reference as FieldReference
            field.type.takeIf { it == field.definingClass && it in stringFieldOwners }
        } ?: throw PatchException("keepunread: no message sentinel in the reaction coroutine")

        val chatIdReads = reactionInstructions.filter { instruction ->
            if (instruction.opcode != Opcode.IGET_OBJECT) return@filter false
            val field = (instruction as ReferenceInstruction).reference as FieldReference
            field.definingClass == messageClass && field.type == "Ljava/lang/String;"
        }
        val chatIdRead = chatIdReads.singleOrNull() ?: throw PatchException(
            "keepunread: ${chatIdReads.size} String reads of $messageClass in the reaction coroutine, expected 1",
        )
        val chatIdField = (chatIdRead as ReferenceInstruction).reference as FieldReference
        val messageToString = classDefBy(messageClass).methods.singleOrNull { it.name == "toString" }
            ?.implementation?.instructions?.toList()
            ?: throw PatchException("keepunread: $messageClass has no toString")
        val chatIdLabel = messageToString.indexOfFirst { instruction ->
            instruction.opcode == Opcode.CONST_STRING &&
                ((instruction as ReferenceInstruction).reference as StringReference).string == ", chatId="
        }
        val printedField = messageToString.drop(chatIdLabel + 1).firstOrNull { instruction ->
            instruction.opcode == Opcode.IGET_OBJECT &&
                ((instruction as ReferenceInstruction).reference as FieldReference).type == "Ljava/lang/String;"
        }?.let { (it as ReferenceInstruction).reference as FieldReference }
        if (chatIdLabel < 0 || printedField?.name != chatIdField.name) {
            throw PatchException("keepunread: $messageClass.${chatIdField.name} is not the printed chatId")
        }

        // The message must still be in its register at the react call: the last write to it before
        // the call must be the move-result of the lookup that returned the message.
        val messageRegister = (chatIdRead as TwoRegisterInstruction).registerB
        val lastWrite = (reactCall - 1 downTo 1).firstOrNull { reactionInstructions[it].writes(messageRegister) }
        val loadedBy = lastWrite?.let {
            (reactionInstructions[it - 1] as? ReferenceInstruction)?.reference as? MethodReference
        }
        if (lastWrite == null || reactionInstructions[lastWrite].opcode != Opcode.MOVE_RESULT_OBJECT ||
            loadedBy?.returnType != messageClass
        ) {
            throw PatchException("keepunread: v$messageRegister does not hold the message at the react call")
        }

        val chatIdRegister = try {
            reactionMethod.findFreeRegister(reactInjectIndex, messageRegister)
        } catch (exception: IllegalArgumentException) {
            throw PatchException("keepunread: no free register after the react call", exception)
        }
        if (chatIdRegister > 15 || messageRegister > 15) {
            throw PatchException("keepunread: iget-object needs v0-v15 (v$chatIdRegister, v$messageRegister)")
        }
        reactionMethod.addInstructions(
            reactInjectIndex,
            """
                iget-object v$chatIdRegister, v$messageRegister, $chatIdField
                invoke-static/range { v$chatIdRegister .. v$chatIdRegister }, $EXTENSION->onReactionSent(Ljava/lang/String;)V
            """,
        )

        // The button on the chat screen, and the reset when the chat closes. ChatHistoryActivity
        // keeps its name, so its methods are found by name.
        val activityClass = mutableClassDefBy(CHAT_HISTORY_ACTIVITY)
        val onCreate = activityClass.methods.single { method ->
            method.name == "onCreate" &&
                method.parameterTypes.map { it.toString() } == listOf("Landroid/os/Bundle;")
        }
        val createThis = onCreate.thisRegister()
        onCreate.addInstructions(
            0,
            "invoke-static/range { v$createThis .. v$createThis }, $EXTENSION->attach(Landroid/app/Activity;)V",
        )
        val onDestroy = activityClass.methods.single { method ->
            method.name == "onDestroy" && method.parameterTypes.isEmpty()
        }
        val destroyThis = onDestroy.thisRegister()
        onDestroy.addInstructions(
            0,
            "invoke-static/range { v$destroyThis .. v$destroyThis }, $EXTENSION->onChatDestroyed(Landroid/app/Activity;)V",
        )

        markLineSettingIncluded("keepChatsUnread")
    }
}
