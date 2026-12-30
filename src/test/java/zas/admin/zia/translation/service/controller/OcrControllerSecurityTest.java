package zas.admin.zia.translation.service.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import zas.admin.zia.translation.service.config.TranslatorAccess;
import zas.admin.zia.translation.service.ocr.OcrJobResponse;
import zas.admin.zia.translation.service.ocr.OcrJobService;
import zas.admin.zia.translation.service.ocr.OcrStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = OcrController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({OcrControllerSecurityTest.MethodSecurityTestConfig.class, TranslatorAccess.class})
@TestPropertySource(properties = "zia.security.translator-groups=" + OcrControllerSecurityTest.TRANSLATOR_GROUP)
class OcrControllerSecurityTest {

    static final String TRANSLATOR_GROUP =
            "cn=TRANSLATOR,ou=DEV,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";
    private static final String OTHER_GROUP =
            "cn=READER,ou=DEV,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";
    private static final MockMultipartFile FILE =
            new MockMultipartFile("file", "scan.pdf", "application/pdf", "%PDF-1.7".getBytes());

    @TestConfiguration
    @EnableMethodSecurity
    static class MethodSecurityTestConfig {
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OcrJobService ocrJobService;

    @Test
    @WithMockUser(authorities = TRANSLATOR_GROUP)
    void callerWithTranslatorGroup_isAllowed() throws Exception {
        when(ocrJobService.find("job-1")).thenReturn(Optional.of(new OcrJobResponse("job-1", OcrStatus.PENDING,
                Instant.now(), 1, List.of(1), List.of(), List.of(), List.of(), null)));

        mockMvc.perform(get(OcrController.BASE_PATH + "/job-1"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(authorities = OTHER_GROUP)
    void callerWithoutTranslatorGroup_isForbidden() throws Exception {
        mockMvc.perform(get(OcrController.BASE_PATH + "/job-1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isForbidden());

        verifyNoInteractions(ocrJobService);
    }

    @Test
    @WithAnonymousUser
    void anonymousCaller_isForbidden() throws Exception {
        mockMvc.perform(get(OcrController.BASE_PATH + "/job-1"))
                .andExpect(status().isForbidden());
        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isForbidden());

        verifyNoInteractions(ocrJobService);
    }
}
