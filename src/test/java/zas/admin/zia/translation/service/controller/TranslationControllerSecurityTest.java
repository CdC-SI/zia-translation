package zas.admin.zia.translation.service.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Import;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RestController;
import zas.admin.zia.translation.service.TranslationMetadataService;
import zas.admin.zia.translation.service.TranslationService;
import zas.admin.zia.translation.service.config.TranslatorAccess;
import zas.admin.zia.translation.service.dto.TranslationJobResponse;
import zas.admin.zia.translation.service.job.JobStatus;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {TranslationController.class, GlobalExceptionHandler.class})
@AutoConfigureMockMvc(addFilters = false)
@Import({TranslationControllerSecurityTest.MethodSecurityTestConfig.class, TranslatorAccess.class})
@TestPropertySource(properties = "zia.security.translator-groups="
        + TranslationControllerSecurityTest.TRANSLATOR_GROUP + ";" + TranslationControllerSecurityTest.ADMIN_GROUP)
class TranslationControllerSecurityTest {

    static final String TRANSLATOR_GROUP =
            "cn=TRANSLATOR,ou=DEV,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";
    static final String ADMIN_GROUP =
            "cn=ADMIN,ou=DEV,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";
    private static final String OTHER_GROUP =
            "cn=READER,ou=DEV,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";
    private static final String TRANSLATOR_GROUP_OTHER_ENV =
            "cn=TRANSLATOR,ou=TEST,ou=MyApp,ou=Applications,ou=Groups,dc=example,dc=org";

    @TestConfiguration
    @EnableMethodSecurity
    static class MethodSecurityTestConfig {
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TranslationService translationService;

    @MockitoBean
    private TranslationMetadataService metadataService;

    @Test
    @WithMockUser(authorities = {OTHER_GROUP, TRANSLATOR_GROUP})
    void callerWithTranslatorGroup_isAllowed() throws Exception {
        when(translationService.getJobStatusResponse("job-1"))
                .thenReturn(Optional.of(new TranslationJobResponse("job-1", JobStatus.PROCESSING)));

        mockMvc.perform(get("/api/translation/jobs/job-1/status"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(authorities = ADMIN_GROUP)
    void callerWithAdminGroup_isAllowed() throws Exception {
        when(translationService.getJobStatusResponse("job-1"))
                .thenReturn(Optional.of(new TranslationJobResponse("job-1", JobStatus.PROCESSING)));

        mockMvc.perform(get("/api/translation/jobs/job-1/status"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(authorities = {OTHER_GROUP, TRANSLATOR_GROUP_OTHER_ENV, "cn=TRANSLATOR", "ROLE_TRANSLATOR"})
    void callerWithoutConfiguredGroup_isForbidden() throws Exception {
        mockMvc.perform(get("/api/translation/jobs/job-1/status"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        verifyNoInteractions(translationService);
    }

    @Test
    @WithAnonymousUser
    void anonymousCaller_isForbidden() throws Exception {
        mockMvc.perform(get("/api/translation/jobs/job-1/status"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(translationService);
    }

    @Test
    void allRestControllers_requireTranslatorRole() throws ClassNotFoundException {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<BeanDefinition> controllers = scanner.findCandidateComponents("zas.admin.zia.translation");

        assertThat(controllers).isNotEmpty();
        for (BeanDefinition controller : controllers) {
            PreAuthorize preAuthorize = Class.forName(controller.getBeanClassName()).getAnnotation(PreAuthorize.class);
            assertThat(preAuthorize)
                    .as("%s must be annotated with @PreAuthorize", controller.getBeanClassName())
                    .isNotNull();
            assertThat(preAuthorize.value()).isEqualTo(TranslatorAccess.PRE_AUTHORIZE_EXPRESSION);
        }
    }
}
