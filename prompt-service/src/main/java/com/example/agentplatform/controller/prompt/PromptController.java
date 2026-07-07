package com.example.agentplatform.controller.prompt;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.auth.CurrentUserContext;
import com.example.agentplatform.domain.prompt.PromptCallLog;
import com.example.agentplatform.domain.prompt.PromptTemplate;
import com.example.agentplatform.domain.prompt.PromptTemplateVersion;
import com.example.agentplatform.service.prompt.PromptService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/prompts")
public class PromptController {
    private final PromptService promptService;

    public PromptController(PromptService promptService) {
        this.promptService = promptService;
    }

    @GetMapping("/templates")
    public ApiResponse<List<PromptTemplate>> templates(@RequestParam(value = "scene", required = false) String scene) {
        return ApiResponse.success(promptService.templates(currentUserId(), scene));
    }

    @PostMapping("/templates")
    public ApiResponse<PromptTemplate> create(@RequestBody PromptTemplateCreateRequest request) {
        return ApiResponse.success(promptService.create(currentUserId(), request));
    }

    @GetMapping("/templates/{templateId}")
    public ApiResponse<PromptTemplateDetail> detail(@PathVariable String templateId) {
        return ApiResponse.success(promptService.detail(currentUserId(), templateId));
    }

    @PostMapping("/templates/{templateId}/versions")
    public ApiResponse<PromptTemplateVersion> addVersion(@PathVariable String templateId, @RequestBody PromptVersionCreateRequest request) {
        return ApiResponse.success(promptService.addVersion(currentUserId(), templateId, request));
    }

    @PostMapping("/templates/{templateId}/activate/{versionId}")
    public ApiResponse<PromptTemplate> activate(@PathVariable String templateId, @PathVariable String versionId) {
        return ApiResponse.success(promptService.activate(currentUserId(), templateId, versionId));
    }

    @PostMapping("/templates/{templateId}/versions/{versionId}/activate")
    public ApiResponse<PromptTemplate> activateVersion(@PathVariable String templateId, @PathVariable String versionId) {
        return ApiResponse.success(promptService.activate(currentUserId(), templateId, versionId));
    }

    @PostMapping("/templates/{templateId}/versions/{versionId}/rollback")
    public ApiResponse<PromptTemplate> rollbackVersion(@PathVariable String templateId, @PathVariable String versionId) {
        return ApiResponse.success(promptService.activate(currentUserId(), templateId, versionId));
    }

    @PostMapping("/templates/{templateId}/enable")
    public ApiResponse<PromptTemplate> enable(@PathVariable String templateId) {
        return ApiResponse.success(promptService.updateStatus(currentUserId(), templateId, "ACTIVE"));
    }

    @PostMapping("/templates/{templateId}/disable")
    public ApiResponse<PromptTemplate> disable(@PathVariable String templateId) {
        return ApiResponse.success(promptService.updateStatus(currentUserId(), templateId, "DISABLED"));
    }

    @PostMapping("/templates/{templateId}/status")
    public ApiResponse<PromptTemplate> status(@PathVariable String templateId, @RequestParam String status) {
        return ApiResponse.success(promptService.updateStatus(currentUserId(), templateId, status));
    }

    @PostMapping("/render")
    public ApiResponse<PromptRenderResponse> render(@RequestBody PromptRenderRequest request) {
        return ApiResponse.success(promptService.render(currentUserId(), request));
    }

    @PostMapping("/render-preview")
    public ApiResponse<PromptRenderResponse> renderPreview(@RequestBody PromptRenderRequest request) {
        return ApiResponse.success(promptService.renderPreview(currentUserId(), request));
    }

    @GetMapping("/call-logs")
    public ApiResponse<List<PromptCallLog>> callLogs(@RequestParam(value = "templateId", required = false) String templateId) {
        return ApiResponse.success(promptService.callLogs(currentUserId(), templateId));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ApiResponse<Void> badRequest(RuntimeException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> error(Exception exception) {
        return ApiResponse.failure("Prompt 服务处理失败：" + exception.getMessage());
    }

    private String currentUserId() {
        return CurrentUserContext.requireCurrentUser().userId();
    }
}

@RestController
@RequestMapping("/api/admin/prompts")
class PromptAdminController {
    private final PromptService promptService;

    PromptAdminController(PromptService promptService) {
        this.promptService = promptService;
    }

    @GetMapping("/users/{userId}/templates")
    public ApiResponse<List<PromptTemplate>> userTemplates(@PathVariable String userId,
                                                           @RequestParam(value = "scene", required = false) String scene) {
        return ApiResponse.success(promptService.templates(userId, scene));
    }
}
