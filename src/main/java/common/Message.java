
package common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class Message {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MessageType type;
    private String requestId;
    private JsonNode payload;

    public Message() {
    }

    public Message(MessageType type, String requestId, JsonNode payload) {
        this.type = type;
        this.requestId = requestId;
        this.payload = payload;
        validate();
    }

    public MessageType getType() {
        return type;
    }

    public void setType(MessageType type) {
        this.type = type;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public JsonNode getPayload() {
        return payload;
    }

    public void setPayload(JsonNode payload) {
        this.payload = payload;
    }

    public String toJson() {
        validate();

        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode message", e);
        }
    }

    public static Message fromJson(String json) {
        try {
            Message message = MAPPER.readValue(json, Message.class);
            message.validate();
            return message;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid message JSON", e);
        }
    }

    private void validate() {
        if (type == null) {
            throw new IllegalArgumentException("Message type is required");
        }

        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("Request ID is required");
        }

        if (payload == null || !payload.isObject()) {
            throw new IllegalArgumentException("Payload must be a JSON object");
        }
    }
}
