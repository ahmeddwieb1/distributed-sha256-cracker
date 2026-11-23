
package common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.UUID;

public class MessageTest {

    public static void main(String[] args) {

        for (MessageType type : MessageType.values()) {

            JsonNode payload = JsonNodeFactory.instance.objectNode()
                    .put("hostname", "worker-01")
                    .put("threadCount", 8);

            Message original = new Message(
                    type,
                    UUID.randomUUID().toString(),
                    payload
            );

            // Encode
            String json = original.toJson();

            // Decode
            Message decoded = Message.fromJson(json);

            // Verify
            if (decoded.getType() != original.getType()
                    || !decoded.getRequestId().equals(original.getRequestId())
                    || !decoded.getPayload().equals(original.getPayload())) {

                throw new AssertionError("Round-trip failed for " + type);
            }

            System.out.println(type + " : PASS");
            System.out.println(json);
        }

        // Invalid message test
        try {
            Message.fromJson("{invalid json}");

            throw new AssertionError("Invalid JSON was accepted");

        } catch (IllegalArgumentException expected) {
            System.out.println("Invalid JSON rejection: PASS");
        }

        System.out.println("\nAll protocol tests passed.");
    }
}
