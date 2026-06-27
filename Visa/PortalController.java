package br.edu.visa.controller;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.nio.file.Files;
import java.nio.file.Path;

@Controller
public class PortalController {

    @GetMapping(value = {"/", "/portal.html"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<Resource> portal() {
        Path portal = Path.of("portal.html");
        if (!Files.isRegularFile(portal)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
            .contentType(MediaType.TEXT_HTML)
            .body(new FileSystemResource(portal));
    }
}
