package com.aoker.platform.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AiToolApprovalController {
    private final AiRuntimeController runtime;

    public AiToolApprovalController(AiRuntimeController runtime) { this.runtime = runtime; }

    @PostMapping("/api/platform/tool-approvals/{approvalId}/decide")
    public JsonNode decide(@PathVariable("approvalId") String approvalId, @RequestBody JsonNode input) {
        return runtime.decideToolApproval(approvalId, input);
    }
}
