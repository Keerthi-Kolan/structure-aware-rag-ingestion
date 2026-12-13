package com.kolan.ragingestion;


import org.springframework.web.bind.annotation.*;


import java.util.Map;

@RestController
@RequestMapping("/api")
public class ChatController {

    private ChatService chatService;

    public ChatController(ChatService summarizeService){
        this.chatService=summarizeService;
    }

    @PostMapping(value="/chat")
    public String query(@RequestBody String question) {
        return chatService.answerUserQuery(question);
    }

}
