package com.aoker.platform.database;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/platform/databases")
public class ApplicationDatabaseController {
    private final ApplicationDatabaseProvisioner provisioner;

    public ApplicationDatabaseController(ApplicationDatabaseProvisioner provisioner) {
        this.provisioner = provisioner;
    }

    @PostMapping("/{systemId}")
    public Map<String, String> provision(@PathVariable String systemId) {
        return provisioner.provision(systemId);
    }
}
