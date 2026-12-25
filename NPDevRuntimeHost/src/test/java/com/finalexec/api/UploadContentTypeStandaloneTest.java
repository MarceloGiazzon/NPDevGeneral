package com.finalexec.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.finalexec.collab.RecordCommentService;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ports.FileStoreContract;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** A body that is not a file upload is the caller's mistake: 415, not a server error. */
class UploadContentTypeStandaloneTest {

    @Test
    @SuppressWarnings("unchecked")
    void aJsonBodyOnTheFileUploadIsRefusedAsUnsupportedMediaType() throws Exception {
        FileStoreContract store = mock(FileStoreContract.class);
        var mvc = MockMvcBuilders.standaloneSetup(new FileUploadController(
                store, (ObjectProvider<CompiledModel>) mock(ObjectProvider.class),
                mock(RuntimeContextService.class))).build();

        mvc.perform(post("/api/files/Doc/attachment").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        verifyNoInteractions(store);
    }

    @Test
    void aJsonBodyOnARecordAttachmentIsRefusedAsUnsupportedMediaType() throws Exception {
        RecordCommentService service = mock(RecordCommentService.class);
        var mvc = MockMvcBuilders.standaloneSetup(
                new RecordCommentController(service, mock(RuntimeContextService.class))).build();

        mvc.perform(post("/api/records/Doc/1/attachments").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        verifyNoInteractions(service);
    }
}
