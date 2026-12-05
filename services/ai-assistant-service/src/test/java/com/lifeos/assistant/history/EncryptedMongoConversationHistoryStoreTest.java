package com.lifeos.assistant.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class EncryptedMongoConversationHistoryStoreTest {

    @Mock private MongoCollection<Document> collection;
    @Mock private FindIterable<Document> messages;
    @Mock private MongoCursor<Document> cursor;

    @Test
    void repeatedReadsIdentifyTheSameStoredMessage() throws Exception {
        var properties = new ConversationHistoryProperties();
        byte[] key = new byte[32];
        byte[] nonce = new byte[12];
        properties.setEncryptionKey(Base64.getEncoder().encodeToString(key));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] ciphertext = cipher.doFinal("Synthetic retained message".getBytes(StandardCharsets.UTF_8));
        ObjectId storedId = new ObjectId("65cfc04f0011223344556677");
        var message = new Document("_id", storedId)
                .append("role", "assistant")
                .append("nonce", Base64.getEncoder().encodeToString(nonce))
                .append("ciphertext", Base64.getEncoder().encodeToString(ciphertext))
                .append("createdAt", Date.from(Instant.EPOCH));
        MongoClient client = mock(MongoClient.class);
        MongoDatabase database = mock(MongoDatabase.class);
        when(client.getDatabase(properties.getDatabase())).thenReturn(database);
        when(database.getCollection(properties.getCollection())).thenReturn(collection);
        when(collection.find(any(org.bson.conversions.Bson.class))).thenReturn(messages);
        when(messages.sort(any())).thenReturn(messages);
        when(messages.limit(properties.getMaxEntriesPerConversation())).thenReturn(messages);
        when(messages.iterator()).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, false, true, false);
        when(cursor.next()).thenReturn(message);

        UUID owner = UUID.randomUUID();
        UUID conversation = UUID.randomUUID();
        try (var store = new EncryptedMongoConversationHistoryStore(properties, client)) {
            UUID expected = UUID.fromString("00000000-65cf-c04f-0011-223344556677");
            assertThat(store.read(owner, conversation)).extracting(AssistantConversationHistoryStore.HistoryEntry::id)
                    .containsExactly(expected);
            assertThat(store.read(owner, conversation)).extracting(AssistantConversationHistoryStore.HistoryEntry::id)
                    .containsExactly(expected);
        }
    }
}
