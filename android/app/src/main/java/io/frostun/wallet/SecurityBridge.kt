package io.frostun.wallet

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import uniffi.frost_core_prototype.Share
import uniffi.frost_core_prototype.Signer

/**
 * Single choke point for the **review-first** signer FFI.
 *
 * The Rust side must export these top-level functions (UniFFI regenerates the
 * Kotlin bindings at build time; the JVM facade is the file class
 * `uniffi.frost_core_prototype.Frost_core_prototypeKt`):
 *
 * ```text
 * #[uniffi::export]
 * pub fn inspect_pczt_for_signer(
 *     pczt: Vec<u8>, ak_hex: String, vault_address_hex: String,
 * ) -> Result<SignerTxView, FfiError>
 * // SignerTxView { intent_hash_hex, sighash_hex, network, vault_ak_hex,
 * //                recipient, amount_zat, fee_zat, memo,
 * //                outputs, unknown_outputs, spends }
 *
 * #[uniffi::export]
 * pub fn distributed_sign_peek(
 *     participant: u16, room_passphrase: String, relay_url: String,
 *     share: Arc<Share>, state_dir: String, timeout_secs: u64,
 * ) -> Result<SignRequestView, FfiError>
 * // SignRequestView { request_id, pczt, intent_hash_hex, initiator,
 * //                   threshold, session_id, vault_ak_hex }
 *
 * #[uniffi::export]
 * pub fn distributed_sign_commit(
 *     participant: u16, room_passphrase: String, relay_url: String,
 *     share: Arc<Share>, request_id: String, approved_intent_hash_hex: String,
 *     state_dir: String, timeout_secs: u64,
 * ) -> Result<String, FfiError>
 *
 * #[uniffi::export]
 * pub fn distributed_sign_reject(
 *     participant: u16, room_passphrase: String, relay_url: String,
 *     request_id: String, reason: String, state_dir: String,
 * ) -> Result<(), FfiError>
 *
 * #[uniffi::export]
 * impl Signer {
 *     pub fn sign_with_alpha_checked(
 *         &self, package: Vec<u8>, alpha_hex: String, expected_sighash_hex: String,
 *     ) -> Result<Vec<u8>, FfiError>
 * }
 *
 * // ---- roster-bound vaults (device identities) ----
 *
 * #[uniffi::export]
 * pub fn identity_generate() -> Arc<IdentityHandle>
 * pub fn identity_generate_in(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError>
 * pub fn identity_load(state_dir: String) -> Result<Arc<IdentityHandle>, FfiError>
 * pub fn identity_save(handle: Arc<IdentityHandle>, state_dir: String) -> Result<(), FfiError>
 * pub fn identity_public_hex(handle: Arc<IdentityHandle>) -> String
 * pub fn identity_fingerprint(handle: Arc<IdentityHandle>) -> String
 * pub fn identity_verify(public_hex: String, message_hex: String, sig_hex: String)
 *     -> Result<bool, FfiError>
 *
 * pub fn dkg_run_authenticated_bootstrap(
 *     participant: u16, room_passphrase: String, relay_url: String,
 *     max_signers: u16, threshold: u16, identity_handle: Arc<IdentityHandle>,
 *     state_dir: String, timeout_secs: u64,
 * ) -> Result<Arc<Share>, FfiError>
 *
 * pub fn roster_adopt(
 *     participant: u16, room_passphrase: String, relay_url: String, share: Arc<Share>,
 *     identity_handle: Arc<IdentityHandle>, state_dir: String, timeout_secs: u64,
 * ) -> Result<String, FfiError>
 * // returns JSON { rosterHashHex, threshold, maxSigners,
 * //   slots:[{slot, fingerprint, identityPubHex, verifyingShareHex}],
 * //   adopted:[], missing:[] }
 *
 * pub fn roster_state(state_dir: String, room_passphrase: String) -> String
 *
 * pub fn distributed_sign_start_pczt(
 *     participant: u16, room_passphrase: String, relay_url: String,
 *     pczt_bytes: Vec<u8>, share: Arc<Share>, identity_handle: Arc<IdentityHandle>,
 *     state_dir: String, timeout_secs: u64, threshold: u16,
 * ) -> Result<String, FfiError>
 * ```
 *
 * Calls are made through reflection so this app keeps compiling until the
 * bindings are regenerated. Missing symbols fail closed: the signer refuses to
 * approve instead of falling back to blind signing. When the Rust side lands,
 * this object is the only place to swap reflection for direct calls.
 */
object SecurityBridge {

    private val FACADE_CANDIDATES = listOf(
        "uniffi.frost_core_prototype.Frost_core_prototypeKt",
        "uniffi.frost_core_prototype.FrostCorePrototypeKt",
        "uniffi.frost_core_prototype.frost_core_prototypeKt",
    )

    /** Raised when the regenerated bindings are not present in this build. */
    class FfiUnavailable(message: String) : IllegalStateException(message)

    fun inspectAvailable(): Boolean = findMethod("inspectPcztForSigner", 3) != null

    fun peekAvailable(): Boolean =
        findMethod("distributedSignPeek", 6) != null &&
            findMethod("distributedSignCommit", 8) != null &&
            findMethod("distributedSignReject", 6) != null

    /** Device identity + roster-bound DKG/signing symbols from the new core. */
    fun identityAvailable(): Boolean =
        findMethod("identityLoad", 1) != null &&
            findMethod("identityGenerateIn", 1) != null &&
            findMethod("identityPublicHex", 1) != null &&
            findMethod("identityFingerprint", 1) != null

    fun bootstrapAvailable(): Boolean =
        findMethod("dkgRunAuthenticatedBootstrap", 8) != null

    fun rosterAvailable(): Boolean =
        findMethod("rosterAdopt", 7) != null &&
            findMethod("rosterState", 2) != null

    fun pcztStartAvailable(): Boolean =
        findMethod("distributedSignStartPczt", 9) != null

    /** Human-readable contract status for the diagnostics screen. */
    fun contractStatus(): String {
        val inspect = inspectAvailable()
        val peek = peekAvailable()
        val checked = Signer::class.java.methods.any { it.name == "signWithAlphaChecked" }
        return buildString {
            appendLine("inspectPcztForSigner: ${if (inspect) "available" else "MISSING"}")
            appendLine("distributedSignPeek/Commit/Reject: ${if (peek) "available" else "MISSING"}")
            appendLine("Signer.signWithAlphaChecked: ${if (checked) "available" else "MISSING"}")
            appendLine("device identity: ${if (identityAvailable()) "available" else "MISSING"}")
            appendLine("dkgRunAuthenticatedBootstrap: ${if (bootstrapAvailable()) "available" else "MISSING"}")
            appendLine("rosterAdopt/rosterState: ${if (rosterAvailable()) "available" else "MISSING"}")
            appendLine("distributedSignStartPczt: ${if (pcztStartAvailable()) "available" else "MISSING"}")
            append("fallback: roster-bound operations are refused when missing")
        }
    }

    // ---------- device identity (opaque handle, never leaves memory) ----------

    fun identityLoad(stateDir: String): Any =
        call("identityLoad", listOf(stateDir))
            ?: throw FfiUnavailable("identityLoad returned no handle.")

    fun identityGenerateIn(stateDir: String): Any =
        call("identityGenerateIn", listOf(stateDir))
            ?: throw FfiUnavailable("identityGenerateIn returned no handle.")

    fun identityPublicHex(handle: Any): String =
        call("identityPublicHex", listOf(handle))?.toString().orEmpty()

    fun identityFingerprint(handle: Any): String =
        call("identityFingerprint", listOf(handle))?.toString().orEmpty()

    // ---------- roster-bound vault creation / signing ----------

    fun dkgRunAuthenticatedBootstrap(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        maxSigners: Int,
        threshold: Int,
        identityHandle: Any,
        stateDir: String,
        timeoutSecs: Long,
    ): Share {
        val raw = call(
            "dkgRunAuthenticatedBootstrap",
            listOf(
                participant,
                roomPassphrase,
                relayUrl,
                maxSigners,
                threshold,
                identityHandle,
                stateDir,
                timeoutSecs,
            ),
        )
        return raw as? Share
            ?: throw FfiUnavailable("dkgRunAuthenticatedBootstrap did not return a share.")
    }

    fun rosterAdopt(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        share: Share,
        identityHandle: Any,
        stateDir: String,
        timeoutSecs: Long,
    ): String {
        val raw = call(
            "rosterAdopt",
            listOf(
                participant,
                roomPassphrase,
                relayUrl,
                share,
                identityHandle,
                stateDir,
                timeoutSecs,
            ),
        ) ?: throw FfiUnavailable("rosterAdopt returned no roster.")
        return raw as? String ?: raw.toString()
    }

    /** Roster JSON for this state dir + room, or "" when there is no roster. */
    fun rosterState(stateDir: String, roomPassphrase: String): String =
        call("rosterState", listOf(stateDir, roomPassphrase))?.toString().orEmpty()

    /** Coordinator: publish an inspected PCZT with the roster-bound protocol. */
    fun distributedSignStartPczt(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        pczt: ByteArray,
        share: Share,
        identityHandle: Any,
        stateDir: String,
        timeoutSecs: Long,
        threshold: Int,
    ): String {
        if (pczt.isEmpty()) {
            throw FfiUnavailable("Refusing to start roster-bound signing without a PCZT.")
        }
        return call(
            "distributedSignStartPczt",
            listOf(
                participant,
                roomPassphrase,
                relayUrl,
                pczt,
                share,
                identityHandle,
                stateDir,
                timeoutSecs,
                threshold,
            ),
        )?.toString()
            ?: throw FfiUnavailable("distributedSignStartPczt returned no signature.")
    }

    // ---------- review-first signer ----------

    fun inspect(
        pczt: ByteArray,
        akHex: String,
        vaultAddressHex: String,
    ): SignerTxViewData {
        if (pczt.isEmpty()) {
            throw FfiUnavailable("The signing request contains no PCZT bytes.")
        }
        val raw = call(
            "inspectPcztForSigner",
            listOf(pczt, akHex, vaultAddressHex),
        ) ?: throw FfiUnavailable("inspectPcztForSigner returned no view.")

        return SignerTxViewData(
            intentHashHex = text(raw, "intentHashHex"),
            sighashHex = text(raw, "sighashHex"),
            network = text(raw, "network"),
            vaultAkHex = text(raw, "vaultAkHex"),
            recipient = text(raw, "recipient"),
            amountZat = number(raw, "amountZat"),
            feeZat = number(raw, "feeZat"),
            memo = text(raw, "memo"),
            outputs = textList(raw, "outputs"),
            unknownOutputs = textList(raw, "unknownOutputs"),
            spends = count(raw, "spends").toInt(),
        )
    }

    fun peek(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        share: Share,
        stateDir: String,
        timeoutSecs: Long,
    ): SignRequestData {
        val raw = call(
            "distributedSignPeek",
            listOf(
                participant,
                roomPassphrase,
                relayUrl,
                share,
                stateDir,
                timeoutSecs,
            ),
        ) ?: throw FfiUnavailable("distributedSignPeek returned no request.")

        val requestId = text(raw, "requestId")
        if (requestId.isBlank()) {
            throw FfiUnavailable("The received signing request has no request id.")
        }
        return SignRequestData(
            requestId = requestId,
            pczt = bytes(raw, "pczt"),
            intentHashHex = text(raw, "intentHashHex"),
            initiator = count(raw, "initiator").toInt(),
            threshold = count(raw, "threshold").toInt(),
            sessionId = text(raw, "sessionId"),
            vaultAkHex = text(raw, "vaultAkHex"),
        )
    }

    fun commit(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        share: Share,
        requestId: String,
        approvedIntentHashHex: String,
        stateDir: String,
        timeoutSecs: Long,
    ): String {
        if (approvedIntentHashHex.isBlank()) {
            throw FfiUnavailable("Refusing to commit without an approved intent hash.")
        }
        return call(
            "distributedSignCommit",
            listOf(
                participant,
                roomPassphrase,
                relayUrl,
                share,
                requestId,
                approvedIntentHashHex,
                stateDir,
                timeoutSecs,
            ),
        )?.let { it as? String ?: it.toString() }
            ?: throw FfiUnavailable("distributedSignCommit returned nothing.")
    }

    fun reject(
        participant: Int,
        roomPassphrase: String,
        relayUrl: String,
        requestId: String,
        reason: String,
        stateDir: String,
    ) {
        call(
            "distributedSignReject",
            listOf(participant, roomPassphrase, relayUrl, requestId, reason, stateDir),
        )
    }

    /**
     * Round-2 share that Rust cross-checks against `expectedSighashHex`.
     * Returns null when the old binding is present (caller decides whether a
     * checked sign is mandatory).
     */
    fun signShareChecked(
        signer: Signer,
        packageBytes: ByteArray,
        alphaHex: String,
        expectedSighashHex: String,
    ): ByteArray? {
        val method = signer.javaClass.methods.firstOrNull {
            it.name == "signWithAlphaChecked" && it.parameterCount == 3
        } ?: return null
        val result = try {
            method.invoke(signer, packageBytes, alphaHex, expectedSighashHex)
        } catch (t: InvocationTargetException) {
            throw t.targetException ?: t
        }
        return result as? ByteArray
            ?: throw FfiUnavailable("signWithAlphaChecked did not return bytes.")
    }

    // ---------- reflection plumbing ----------

    private fun findMethod(name: String, arity: Int): Method? {
        FACADE_CANDIDATES.forEach { className ->
            val cls = try {
                Class.forName(className)
            } catch (_: Throwable) {
                return@forEach
            }
            cls.methods.firstOrNull { jvmNameMatches(it.name, name) && it.parameterCount == arity }
                ?.let { return it }
        }
        return null
    }

    /**
     * Kotlin mangles the JVM name of a function that takes an unsigned type
     * (UShort, ULong): `dkgRunAuthenticatedBootstrap(participant: UShort, …)`
     * compiles to `dkgRunAuthenticatedBootstrap-d8ESq_o(short, …)`. Matching
     * only the plain name found none of them, so distributed setup, roster
     * adoption and every PCZT signing call reported "not available" (seen on
     * an emulator). The suffix after '-' is the mangling hash; [adapt] already
     * narrows Int to the underlying short.
     */
    fun jvmNameMatches(jvmName: String, name: String): Boolean =
        jvmName == name || (jvmName.startsWith("$name-") && jvmName.indexOf('-', name.length + 1) < 0)

    private fun call(name: String, args: List<Any?>): Any? {
        val method = findMethod(name, args.size) ?: throw FfiUnavailable(
            "The Rust signer API '$name' is not available in this build. " +
                "Regenerate the UniFFI bindings; review-first signing is disabled until then.",
        )
        val receiver = if (Modifier.isStatic(method.modifiers)) {
            null
        } else {
            try {
                method.declaringClass.getField("INSTANCE").get(null)
            } catch (_: Throwable) {
                null
            }
        }
        val adapted = args.mapIndexed { index, arg -> adapt(arg, method.parameterTypes[index]) }
        return try {
            method.invoke(receiver, *adapted.toTypedArray())
        } catch (t: InvocationTargetException) {
            throw t.targetException ?: t
        }
    }

    private fun adapt(arg: Any?, target: Class<*>): Any? = when {
        arg is Int && (target == Short::class.javaPrimitiveType || target == Short::class.java) ->
            arg.toShort()

        arg is Int && (target == Long::class.javaPrimitiveType || target == Long::class.java) ->
            arg.toLong()

        else -> arg
    }

    // ---------- record mapping (best effort across binding revisions) ----------

    private fun property(obj: Any, name: String): Any? {
        val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
        obj.javaClass.methods.forEach { method ->
            // Inline-class return types may be name-mangled (`getX-…`).
            if (method.parameterCount == 0 &&
                (method.name == getter || method.name.startsWith("$getter-"))
            ) {
                return try {
                    method.invoke(obj)
                } catch (_: Throwable) {
                    null
                }
            }
        }
        return null
    }

    private fun text(obj: Any, name: String): String = when (val value = property(obj, name)) {
        null -> ""
        is String -> value
        is ByteArray -> hex(value)
        else -> value.toString()
    }

    private fun number(obj: Any, name: String): Long = asLong(property(obj, name))

    private fun count(obj: Any, name: String): Long = when (val value = property(obj, name)) {
        is List<*> -> value.size.toLong()
        null -> 0L
        // Numeric-looking scalars, including boxed `UShort`/`UInt` value classes,
        // must not degrade to 0 (that would disable the review threshold check).
        else -> asLong(value).takeIf { it != 0L }
            ?: value.toString().trim().toLongOrNull()
            ?: 0L
    }

    private fun bytes(obj: Any, name: String): ByteArray = when (val value = property(obj, name)) {
        is ByteArray -> value
        is List<*> -> value.mapNotNull { (it as? Number)?.toByte() }.toByteArray()
        else -> ByteArray(0)
    }

    private fun textList(obj: Any, name: String): List<String> = when (val value = property(obj, name)) {
        is List<*> -> value.map { describe(it) }
        is Array<*> -> value.map { describe(it) }
        null -> emptyList()
        else -> listOf(describe(value))
    }

    private fun asLong(value: Any?): Long = when (value) {
        null -> 0L
        is Long -> value
        is Int -> if (value < 0) value.toUInt().toLong() else value.toLong()
        is Short -> value.toUShort().toLong()
        is Byte -> value.toUByte().toLong()
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: 0L
        // `UShort`/`UInt`/`ULong` are inline (value) classes: `is UShort` is not
        // allowed. Reflective getters return the boxed instances, so read their
        // decimal text instead of silently returning 0.
        else -> boxedUnsigned(value) ?: value.toString().trim().toLongOrNull() ?: 0L
    }

    /**
     * Boxed unsigned value classes (`kotlin.UShort`, …) are not `Number` and
     * cannot be matched with `is UShort`; their `toString()` is the decimal
     * value, which is what `initiator`/`threshold` need.
     */
    private fun boxedUnsigned(value: Any): Long? = when (value.javaClass.name) {
        "kotlin.UShort", "kotlin.UInt", "kotlin.ULong" ->
            value.toString().trim().toLongOrNull()
        else -> null
    }

    private fun describe(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is ByteArray -> hex(value)
        is Number, is Boolean -> value.toString()
        is List<*> -> value.joinToString(", ") { describe(it) }
        is Map<*, *> -> value.entries.joinToString(", ") { "${it.key}=${describe(it.value)}" }
        else -> {
            val parts = mutableListOf<String>()
            value.javaClass.methods
                .filter { method ->
                    method.parameterCount == 0 &&
                        method.returnType != Void.TYPE &&
                        (
                            method.name.startsWith("get") ||
                                // Boolean record fields (`isChange`) have `is` getters.
                                (method.name.startsWith("is") && method.returnType == java.lang.Boolean.TYPE)
                            ) &&
                        method.name != "getClass" &&
                        method.declaringClass != Any::class.java
                }
                .sortedBy { it.name }
                .take(8)
                .forEach { method ->
                    val field = try {
                        method.invoke(value)
                    } catch (_: Throwable) {
                        null
                    }
                    if (field != null) {
                        // Kotlin mangles getters of unsigned/value-class fields
                        // (`getValueZat-s-VKNKU`); the field name is before the dash.
                        val name = method.name.substringBefore('-')
                        val key = if (name.startsWith("is")) name
                        else name.removePrefix("get").replaceFirstChar { it.lowercaseChar() }
                        parts += "$key=${describe(field)}"
                    }
                }
            parts.joinToString(", ").ifBlank { value.toString() }
        }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
