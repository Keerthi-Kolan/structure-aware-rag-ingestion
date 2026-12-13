package com.kolan.ragingestion.ingestion;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Checks the safety rule: an unknown pipeline is rejected before anything can be deleted. */
@WebMvcTest(IngestionController.class)
class IngestionControllerTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    IngestionService ingestionService;

    @Test
    void unknownPipelineReturns400AndNeverIngests() throws Exception {
        mvc.perform(post("/api/ingest").param("pipeline", "notes"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/ingest").param("pipeline", ""))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/ingest"))
                .andExpect(status().isBadRequest());

        verify(ingestionService, never()).ingest(any());
    }

    @Test
    void knownPipelineIsAcceptedInAnyCase() throws Exception {
        when(ingestionService.ingest(Pipeline.BASELINE))
                .thenReturn(new IngestionService.IngestionResult("BASELINE", "baseline", List.of(), 0));

        mvc.perform(post("/api/ingest").param("pipeline", "baseline"))
                .andExpect(status().isOk());

        verify(ingestionService).ingest(Pipeline.BASELINE);
    }
}
