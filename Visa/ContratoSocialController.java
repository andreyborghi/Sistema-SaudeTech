package br.edu.visa.controller;

import br.edu.visa.service.ContratoSocialService;
import br.edu.visa.service.ContratoSocialService.ResultadoValidacao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

@RestController
@RequestMapping("/api/contrato-social")
@CrossOrigin(origins = "*")
public class ContratoSocialController {

    private static final Logger log = LoggerFactory.getLogger(ContratoSocialController.class);
    private static final long MAX_PDF_SIZE_BYTES = 32L * 1024 * 1024;
    private final ContratoSocialService service;

    public ContratoSocialController(ContratoSocialService service) {
        this.service = service;
    }

    @GetMapping("/health")
    public ResponseEntity<?> health() {
        return ResponseEntity.ok(Map.of("status", "online"));
    }

    /**
     * POST /api/contrato-social/validar
     * Recebe o PDF do contrato social, valida e retorna o resultado detalhado.
     */
    @PostMapping("/validar")
    public ResponseEntity<?> validar(@RequestParam(value = "arquivo", required = false) MultipartFile arquivo) {

        // Validação básica do arquivo
        if (arquivo == null || arquivo.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("erro", "Arquivo vazio"));
        }

        String nome = arquivo.getOriginalFilename() != null
            ? arquivo.getOriginalFilename().toLowerCase() : "";

        if (!nome.endsWith(".pdf")) {
            return ResponseEntity.badRequest()
                .body(Map.of("erro", "Apenas arquivos PDF são aceitos"));
        }

        if (arquivo.getSize() > MAX_PDF_SIZE_BYTES) {
            return ResponseEntity.badRequest()
                .body(Map.of("erro", "Arquivo maior que 32MB não é permitido"));
        }

        try {
            // Salva temporariamente
            Path tempFile = Files.createTempFile("contrato_", ".pdf");
            Files.copy(arquivo.getInputStream(), tempFile, StandardCopyOption.REPLACE_EXISTING);
            File pdfFile = tempFile.toFile();

            log.info("Validando contrato social: {} ({} bytes)", arquivo.getOriginalFilename(), arquivo.getSize());

            ResultadoValidacao resultado = service.validarContratoSocial(pdfFile);

            // Remove o arquivo temporário
            Files.deleteIfExists(tempFile);

            return ResponseEntity.ok(resultado);

        } catch (IOException e) {
            log.error("Erro ao processar arquivo: {}", e.getMessage());
            return ResponseEntity.internalServerError()
                .body(Map.of("erro", "Erro interno ao processar o arquivo: " + e.getMessage()));
        }
    }
}
