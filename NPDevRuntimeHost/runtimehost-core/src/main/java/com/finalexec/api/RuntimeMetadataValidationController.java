package com.finalexec.api;

import com.finalexec.npdev.service.RuntimeMetadataValidationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping({
        "/api/v1/runtime/metadata",
        "/api/runtime/metadata",
        "/api/v1/admin/runtime/metadata",
        "/api/admin/runtime/metadata"
})
public class RuntimeMetadataValidationController {

    private final RuntimeMetadataValidationService runtimeMetadataValidationService;
    private final AdminRoleGuard adminRoleGuard;

    public RuntimeMetadataValidationController(
            RuntimeMetadataValidationService runtimeMetadataValidationService, AdminRoleGuard adminRoleGuard) {
        this.runtimeMetadataValidationService = runtimeMetadataValidationService;
        this.adminRoleGuard = adminRoleGuard;
    }

    @PostMapping("/validate")
    public Map<String, Object> validate(@RequestBody(required = false) String modelJson, HttpServletRequest request) {
        adminRoleGuard.require(request);
        return runtimeMetadataValidationService.validate(modelJson);
    }
}
