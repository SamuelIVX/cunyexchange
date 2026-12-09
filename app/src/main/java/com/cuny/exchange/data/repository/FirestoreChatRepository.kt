package com.cuny.exchange.data.repository

import android.content.Context
import android.net.Uri
import com.cuny.exchange.data.model.Listing
import com.cuny.exchange.data.model.Message
import com.cuny.exchange.data.model.Thread
import com.cuny.exchange.data.model.User
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

class FirestoreChatRepository(
    private val context: Context? = null,
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
) : ChatRepository {

    override fun getThreadsFlow(userId: String): Flow<List<Thread>> = callbackFlow {
        val buyerThreads = mutableMapOf<String, Thread>()
        val sellerThreads = mutableMapOf<String, Thread>()
        var buyerReady = false
        var sellerReady = false

        fun emitCombined() {
            if (!buyerReady || !sellerReady) return
            val combined = (buyerThreads.values + sellerThreads.values)
                .distinctBy { it.id }
                .sortedByDescending { it.lastUpdated.seconds }
            trySend(combined)
        }

        val buyerQuery = firestore.collection("threads")
            .whereEqualTo("buyerId", userId)
        val buyerListener = buyerQuery.addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            buyerThreads.clear()
            snapshot?.documents?.forEach { doc ->
                runCatching { doc.toObject(Thread::class.java)?.copy(id = doc.id) }
                    .getOrNull()
                    ?.let { buyerThreads[doc.id] = it }
            }
            buyerReady = true
            emitCombined()
        }

        val sellerQuery = firestore.collection("threads")
            .whereEqualTo("sellerId", userId)
        val sellerListener = sellerQuery.addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            sellerThreads.clear()
            snapshot?.documents?.forEach { doc ->
                runCatching { doc.toObject(Thread::class.java)?.copy(id = doc.id) }
                    .getOrNull()
                    ?.let { sellerThreads[doc.id] = it }
            }
            sellerReady = true
            emitCombined()
        }

        awaitClose {
            buyerListener.remove()
            sellerListener.remove()
        }
    }

    override fun getThreadFlow(threadId: String): Flow<Thread?> = callbackFlow {
        val docRef = firestore.collection("threads").document(threadId)
        val listener = docRef.addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            val thread = snapshot?.takeIf { it.exists() }?.let { doc ->
                try {
                    doc.toObject(Thread::class.java)?.copy(id = doc.id)
                } catch (_: Exception) {
                    null
                }
            }
            trySend(thread)
        }

        awaitClose { listener.remove() }
    }

    override fun getMessagesFlow(threadId: String): Flow<List<Message>> = callbackFlow {
        val query = firestore.collection("threads")
            .document(threadId)
            .collection("messages")
            .orderBy("createdAt", Query.Direction.ASCENDING)

        val listener = query.addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            val messages = snapshot?.documents?.mapNotNull { doc ->
                try {
                    doc.toObject(Message::class.java)?.copy(id = doc.id)
                } catch (_: Exception) {
                    null
                }
            } ?: emptyList()
            trySend(messages)
        }

        awaitClose { listener.remove() }
    }

    override suspend fun sendMessage(
        threadId: String,
        text: String,
        onEventualFailure: (Throwable) -> Unit
    ): Result<Unit> = runCatching {
        val currentUserId = auth.currentUser?.uid
            ?: throw IllegalStateException("User not authenticated")

        val threadRef = firestore.collection("threads").document(threadId)
        val threadDoc = threadRef.get().await()
        if (!threadDoc.exists()) {
            throw IllegalArgumentException("Thread not found: $threadId")
        }

        val buyerId = threadDoc.getString("buyerId").orEmpty()
        val sellerId = threadDoc.getString("sellerId").orEmpty()
        if (currentUserId != buyerId && currentUserId != sellerId) {
            throw IllegalAccessException("User is not a participant in this thread")
        }

        val userDoc = firestore.collection("users").document(currentUserId).get().await()
        val senderName = userDoc.getString("displayName") ?: "Student"
        val counterpartId = if (currentUserId == buyerId) sellerId else buyerId

        val messageRef = threadRef.collection("messages").document()
        val now = Timestamp.now()

        val batchTask = firestore.runBatch { batch ->
            // 1. Insert message document
            batch.set(
                messageRef,
                mapOf(
                    "id" to messageRef.id,
                    "senderId" to currentUserId,
                    "senderName" to senderName,
                    "text" to text,
                    "createdAt" to now
                )
            )

            // 2. Atomically update parent thread summary and unreadUserIds
            batch.update(
                threadRef,
                mapOf(
                    "lastMessage" to text,
                    "lastUpdated" to now,
                    "unreadUserIds" to FieldValue.arrayUnion(counterpartId)
                )
            )
        }
        // Timeout is intentional: the write stays queued while offline.
        val finishedInTime = withTimeoutOrNull(3000L) {
            batchTask.await()
            true
        }
        if (finishedInTime == null) {
            batchTask.addOnFailureListener { e ->
                android.util.Log.w("FirestoreChatRepository", "Deferred message write failed", e)
                onEventualFailure(e)
            }
        }
        Unit
    }

    override suspend fun markThreadRead(threadId: String, userId: String): Result<Unit> = runCatching {
        firestore.collection("threads")
            .document(threadId)
            .update("unreadUserIds", FieldValue.arrayRemove(userId))
            .await()
        Unit
    }

    override suspend fun getOrCreateThread(listing: Listing, buyer: User): Result<String> = runCatching {
        val caller = auth.currentUser ?: error("Sign in to open a chat")
        require(caller.uid == buyer.id) { "Buyer must be the signed-in user" }
        // Query authorized participant threads for this listing and buyer
        val existing = firestore.collection("threads")
            .whereEqualTo("listingId", listing.id)
            .whereEqualTo("buyerId", buyer.id)
            .limit(1)
            .get()
            .await()

        val existingDoc = existing.documents.firstOrNull()
        if (existingDoc != null) {
            return@runCatching existingDoc.id
        }

        // Fetch verified participant profile data to satisfy Firestore security rules
        val sellerDoc = firestore.collection("users").document(listing.sellerId).get().await()
        val sellerName = sellerDoc.getString("displayName") ?: listing.sellerName.ifBlank { "CUNY Student" }
        val sellerCampus = sellerDoc.getString("campus") ?: listing.campus

        val buyerDoc = firestore.collection("users").document(buyer.id).get().await()
        val buyerName = buyerDoc.getString("displayName") ?: buyer.displayName.ifBlank { "CUNY Student" }
        val buyerCampus = buyerDoc.getString("campus") ?: buyer.campus

        val threadId = "${listing.id}_${buyer.id}"
        val newThread = Thread(
            id = threadId,
            listingId = listing.id,
            listingTitle = listing.title,
            buyerId = buyer.id,
            sellerId = listing.sellerId,
            buyerName = buyerName,
            sellerName = sellerName,
            buyerCampus = buyerCampus,
            sellerCampus = sellerCampus,
            lastMessage = "",
            lastUpdated = Timestamp.now(),
            unreadUserIds = emptyList()
        )

        val token = caller.getIdToken(false).await().token ?: error("Sign in to open a chat")
        val created = createThreadIfAbsent(newThread, token)
        if (!created) {
            val existingThread = firestore.collection("threads").document(threadId)
                .get(Source.SERVER).await()
            check(existingThread.getString("buyerId") == buyer.id &&
                existingThread.getString("listingId") == listing.id &&
                existingThread.getString("sellerId") == listing.sellerId) {
                "Existing chat does not match this listing"
            }
        }
        threadId
    }

    // Firestore's createDocument operation never overwrites an existing inbox summary.
    private suspend fun createThreadIfAbsent(thread: Thread, token: String): Boolean = withContext(Dispatchers.IO) {
        val settings = firestore.firestoreSettings
        val project = requireNotNull(firestore.app.options.projectId)
        val uri = Uri.Builder()
            .scheme(if (settings.isSslEnabled) "https" else "http")
            .encodedAuthority(settings.host)
            .appendPath("v1").appendPath("projects").appendPath(project)
            .appendPath("databases").appendPath("(default)").appendPath("documents")
            .appendPath("threads").appendQueryParameter("documentId", thread.id).build()
        val fields = JSONObject()
        mapOf(
            "id" to thread.id, "listingId" to thread.listingId, "listingTitle" to thread.listingTitle,
            "buyerId" to thread.buyerId, "sellerId" to thread.sellerId,
            "buyerName" to thread.buyerName, "sellerName" to thread.sellerName,
            "buyerCampus" to thread.buyerCampus, "sellerCampus" to thread.sellerCampus,
            "lastMessage" to ""
        ).forEach { (key, value) -> fields.put(key, JSONObject().put("stringValue", value)) }
        fields.put("lastUpdated", JSONObject().put("timestampValue", thread.lastUpdated.toDate().toInstant().toString()))
        fields.put("unreadUserIds", JSONObject().put("arrayValue", JSONObject().put("values", JSONArray())))
        val connection = URL(uri.toString()).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(JSONObject().put("fields", fields).toString().toByteArray(Charsets.UTF_8)) }
            when (val status = connection.responseCode) {
                in 200..299 -> true
                HttpURLConnection.HTTP_CONFLICT -> false
                else -> throw IOException("Could not create chat (HTTP $status)")
            }
        } finally {
            connection.disconnect()
        }
    }
}
