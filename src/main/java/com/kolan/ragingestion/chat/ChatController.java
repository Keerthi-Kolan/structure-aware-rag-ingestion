package com.kolan.ragingestion.chat;

import com.kolan.ragingestion.ingestion.Pipeline;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** Example: POST /api/chat?pipeline=baseline with the question as raw text. */
    @PostMapping("/chat")
    public String query(@RequestBody String question,
                        @RequestParam(defaultValue = "structured") String pipeline) {
        return chatService.answerUserQuery(question, Pipeline.fromParam(pipeline));
    }
}
