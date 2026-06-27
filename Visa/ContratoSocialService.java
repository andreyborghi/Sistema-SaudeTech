package br.edu.visa.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serviço de validação do Contrato Social via PDFBox.
 *
 * Responsabilidades:
 *  1. Extrair texto do PDF (sem OCR — apenas texto digital embutido)
 *  2. Verificar se é a ÚLTIMA versão contratual (data de alteração mais recente)
 *  3. Verificar se a atividade descrita é compatível com FARMÁCIA DE MANIPULAÇÃO
 */
@Service
public class ContratoSocialService {

    private static final Logger log = LoggerFactory.getLogger(ContratoSocialService.class);
    private static final String OPENAI_RESPONSES_URL = "https://api.openai.com/v1/responses";
    private static final String DEFAULT_OPENAI_MODEL = "gpt-5.4-mini";
    private static final String PDF_DATA_URL_PREFIX = "data:application/pdf;base64,";
    private static final int TEXTO_MINIMO_PDFBOX = 100;
    private static final int LETRAS_DIGITOS_MINIMOS_PDFBOX = 60;
    private static final int PALAVRAS_MINIMAS_PDFBOX = 12;
    private static final List<String> OPENAI_ENV_FILES = List.of(".env.local", ".env");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .build();

    // ── CNAE e termos aceitos para farmácia de manipulação ──────────────────
    // CNAE 4771-7/01 = Comércio varejista de produtos farmacêuticos
    // CNAE 2121-1/01 = Fabricação de medicamentos alopáticos para uso humano (manipulação)
    private static final List<String> CNAE_FARMA = List.of(
        "4771-7/01", "4771701", "47717", "2121-1/01", "2121101", "21211"
    );

    private static final List<String> TERMOS_ATIVIDADE_FARMA = List.of(
        "farmácia de manipulação",
        "farmacia de manipulacao",
        "manipulação de medicamentos",
        "manipulacao de medicamentos",
        "manipulação farmacêutica",
        "manipulacao farmaceutica",
        "produtos farmacêuticos",
        "produtos farmaceuticos",
        "magistral",
        "manipulação magistral",
        "fórmulas magistrais",
        "formulas magistrais",
        "dispensação farmacêutica",
        "dispensacao farmaceutica",
        "farmácia",
        "farmacia"
    );

    // Termos que indicam outras atividades INCOMPATÍVEIS (exclusivos)
    private static final List<String> TERMOS_INCOMPATIVEIS = List.of(
        "comércio de armas",
        "combustíveis",
        "transportadora",
        "construção civil",
        "serviços de limpeza",
        "restaurante",
        "alimentação"
    );

    // Padrões de data para detectar alterações contratuais
    private static final List<Pattern> PADROES_DATA = List.of(
        // "Alterado em 15 de março de 2024"
        Pattern.compile(
            "(?:alterado|registrado|arquivado|aprovado|assinado)\\s+(?:em\\s+)?" +
            "(\\d{1,2})\\s+de\\s+(\\w+)\\s+de\\s+(\\d{4})",
            Pattern.CASE_INSENSITIVE),
        // "Alteração: 15/03/2024" ou "Data: 15/03/2024"
        Pattern.compile(
            "(?:alterac[aã]o|data|registro|arquivamento)[:\\s]+([0-9]{1,2}/[0-9]{1,2}/[0-9]{4})",
            Pattern.CASE_INSENSITIVE),
        // "15 de março de 2024" isolado em contexto de contrato
        Pattern.compile(
            "\\b(\\d{1,2})\\s+de\\s+(janeiro|fevereiro|março|marco|abril|maio|junho|" +
            "julho|agosto|setembro|outubro|novembro|dezembro)\\s+de\\s+(\\d{4})\\b",
            Pattern.CASE_INSENSITIVE),
        // "15/03/2024"
        Pattern.compile("\\b([0-9]{1,2})/([0-9]{1,2})/([0-9]{4})\\b")
    );

    // ── Resultado da validação ────────────────────────────────────────────────

    public record ResultadoValidacao(
        boolean valido,
        boolean isUltimaVersao,
        boolean atividadeCompativel,
        String dataUltimaAlteracao,
        String atividadeEncontrada,
        String cnaeEncontrado,
        List<String> termosFarmaEncontrados,
        List<String> alertas,
        List<String> erros,
        String textoExtraido,
        MetadadosPdf metadados
    ) {}

    public record MetadadosPdf(
        String titulo,
        String autor,
        String criador,
        String dataCriacao,
        String dataModificacao,
        int numeroPaginas
    ) {}

    // ── Método principal ──────────────────────────────────────────────────────

    /**
     * Valida o contrato social de uma farmácia de manipulação.
     *
     * @param pdfFile Arquivo PDF do contrato social
     * @return ResultadoValidacao com todos os detalhes da análise
     */
    public ResultadoValidacao validarContratoSocial(File pdfFile) {
        log.info("Iniciando validação do contrato social: {}", pdfFile.getName());

        List<String> alertas = new ArrayList<>();
        List<String> erros   = new ArrayList<>();
        String textoExtraido = "";
        MetadadosPdf metadados = null;

        try (PDDocument document = Loader.loadPDF(pdfFile)) {

            // 1. Extrair metadados do PDF
            metadados = extrairMetadados(document);
            log.info("PDF carregado: {} páginas, criado em {}",
                metadados.numeroPaginas(), metadados.dataCriacao());

            // 2. Extrair texto completo
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            textoExtraido = stripper.getText(document);

            if (!temTextoDigitalAproveitavel(textoExtraido)) {
                log.info("PDFBox não extraiu texto digital aproveitável; usando leitura complementar pela OpenAI.");
                alertas.add("PDFBox não encontrou texto digital suficiente; leitura complementar feita pela API OpenAI.");
                return validarComOpenAI(pdfFile, textoExtraido, metadados, alertas);
            }

            log.info("Texto extraído: {} caracteres", textoExtraido.length());

            // 3. Verificar última versão contratual
            String dataUltimaAlteracao = detectarUltimaAlteracao(textoExtraido, alertas);

            // 4. Verificar compatibilidade de atividade com farmácia de manipulação
            String atividadeEncontrada = extrairAtividade(textoExtraido);
            String cnaeEncontrado      = extrairCnae(textoExtraido);
            List<String> termosFarma   = detectarTermosFarmacia(textoExtraido);
            boolean atividadeCompativel = verificarCompatibilidade(textoExtraido, termosFarma, cnaeEncontrado, alertas, erros);

            // 5. Verificar se parece ser "última versão" (critérios adicionais)
            boolean isUltimaVersao = verificarUltimaVersao(textoExtraido, dataUltimaAlteracao, alertas);

            boolean valido = isUltimaVersao && atividadeCompativel && erros.isEmpty();

            log.info("Validação concluída — válido={}, últimaVersão={}, atividade={}",
                valido, isUltimaVersao, atividadeCompativel);

            return new ResultadoValidacao(
                valido, isUltimaVersao, atividadeCompativel,
                dataUltimaAlteracao, atividadeEncontrada, cnaeEncontrado,
                termosFarma, alertas, erros, textoExtraido, metadados
            );

        } catch (IOException e) {
            log.error("Erro ao processar PDF: {}", e.getMessage());
            erros.add("Erro ao abrir o PDF: " + e.getMessage());
            return new ResultadoValidacao(false, false, false,
                null, null, null, List.of(), alertas, erros, textoExtraido, metadados);
        }
    }

    static boolean temTextoDigitalAproveitavel(String texto) {
        String textoNormalizado = normalizarTextoPdfBox(texto);
        if (textoNormalizado.length() < TEXTO_MINIMO_PDFBOX) {
            return false;
        }

        long letrasOuDigitos = textoNormalizado.codePoints()
            .filter(Character::isLetterOrDigit)
            .count();
        if (letrasOuDigitos < LETRAS_DIGITOS_MINIMOS_PDFBOX) {
            return false;
        }

        long palavras = Arrays.stream(textoNormalizado.split(" "))
            .filter(ContratoSocialService::temLetraOuDigito)
            .count();
        return palavras >= PALAVRAS_MINIMAS_PDFBOX;
    }

    private static String normalizarTextoPdfBox(String texto) {
        if (texto == null) {
            return "";
        }
        return texto.replace('\u0000', ' ').replaceAll("\\s+", " ").trim();
    }

    private static boolean temLetraOuDigito(String value) {
        return value != null && value.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    // ── Fallback OpenAI quando o PDFBox não extrai texto suficiente ─────────

    private ResultadoValidacao validarComOpenAI(File pdfFile, String textoPdfBox,
                                                MetadadosPdf metadados, List<String> alertasPdfBox) {
        List<String> alertas = new ArrayList<>(alertasPdfBox);
        List<String> erros = new ArrayList<>();

        try {
            ResultadoOpenAI resultado = analisarPdfComOpenAI(pdfFile);
            alertas.addAll(resultado.alertas());
            erros.addAll(resultado.erros());

            String resumo = resultado.resumoDocumento();
            if (resumo == null || resumo.isBlank()) {
                alertas.add("A OpenAI analisou o arquivo, mas não retornou resumo do documento.");
                resumo = "(sem resumo retornado)";
            }

            String textoExtraido = "[Leitura complementar feita pela API OpenAI após PDFBox não extrair texto suficiente]\n\n"
                + resumo.trim();
            if (textoPdfBox != null && !textoPdfBox.isBlank()) {
                textoExtraido += "\n\n[Texto parcial extraído pelo PDFBox]\n" + textoPdfBox.trim();
            }

            boolean valido = resultado.isUltimaVersao()
                && resultado.atividadeCompativel()
                && erros.isEmpty();

            return new ResultadoValidacao(
                valido,
                resultado.isUltimaVersao(),
                resultado.atividadeCompativel(),
                resultado.dataUltimaAlteracao(),
                resultado.atividadeEncontrada(),
                resultado.cnaeEncontrado(),
                resultado.termosFarmaEncontrados(),
                alertas,
                erros,
                textoExtraido,
                metadados
            );

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Leitura complementar pela OpenAI interrompida: {}", e.getMessage());
            erros.add("PDFBox não extraiu texto suficiente e a leitura pela OpenAI foi interrompida.");
        } catch (IOException e) {
            log.error("Falha na leitura complementar pela OpenAI: {}", e.getMessage());
            erros.add("PDFBox não extraiu texto suficiente e a leitura pela OpenAI falhou: " + e.getMessage());
        }

        return new ResultadoValidacao(false, false, false,
            null, null, null, List.of(), alertas, erros,
            textoPdfBox != null ? textoPdfBox : "", metadados);
    }

    private ResultadoOpenAI analisarPdfComOpenAI(File pdfFile) throws IOException, InterruptedException {
        String apiKey = obterOpenAIApiKey();
        String base64Pdf = Base64.getEncoder().encodeToString(Files.readAllBytes(pdfFile.toPath()));

        Map<String, Object> requestBody = montarRequisicaoOpenAI(pdfFile.getName(), base64Pdf);
        String jsonBody = objectMapper.writeValueAsString(requestBody);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(OPENAI_RESPONSES_URL))
            .timeout(Duration.ofSeconds(90))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
            .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("OpenAI HTTP " + response.statusCode() + ": " + resumir(response.body(), 500));
        }

        JsonNode root = objectMapper.readTree(response.body());
        String outputText = extrairTextoDaRespostaOpenAI(root);
        if (outputText == null || outputText.isBlank()) {
            throw new IOException("resposta da OpenAI não contém texto estruturado");
        }

        JsonNode parsed = objectMapper.readTree(outputText);
        return new ResultadoOpenAI(
            parsed.path("valido").asBoolean(false),
            parsed.path("isUltimaVersao").asBoolean(false),
            parsed.path("atividadeCompativel").asBoolean(false),
            textoOuNull(parsed.get("dataUltimaAlteracao")),
            textoOuNull(parsed.get("atividadeEncontrada")),
            textoOuNull(parsed.get("cnaeEncontrado")),
            listaStrings(parsed.get("termosFarmaEncontrados")),
            listaStrings(parsed.get("alertas")),
            listaStrings(parsed.get("erros")),
            textoOuNull(parsed.get("resumoDocumento"))
        );
    }

    private String obterOpenAIApiKey() throws IOException {
        String apiKey = obterConfiguracaoOpenAI("OPENAI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("OPENAI_API_KEY não configurada em variável de ambiente, .env.local ou .env");
        }
        return apiKey;
    }

    private String modeloOpenAI() throws IOException {
        String model = obterConfiguracaoOpenAI("OPENAI_MODEL");
        return model != null && !model.isBlank() ? model.trim() : DEFAULT_OPENAI_MODEL;
    }

    private String obterConfiguracaoOpenAI(String chave) throws IOException {
        String envValue = System.getenv(chave);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String propertyValue = System.getProperty(chave);
        if (propertyValue != null && !propertyValue.isBlank()) {
            return propertyValue.trim();
        }

        return lerConfiguracaoOpenAIArquivoLocal(chave);
    }

    private String lerConfiguracaoOpenAIArquivoLocal(String chave) throws IOException {
        for (String filename : OPENAI_ENV_FILES) {
            Path path = Path.of(filename);
            if (!Files.isRegularFile(path)) {
                continue;
            }

            for (String rawLine : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).trim();
                }

                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }

                String key = line.substring(0, separator).trim();
                if (!chave.equals(key)) {
                    continue;
                }

                return removerAspasEnv(line.substring(separator + 1).trim());
            }
        }
        return null;
    }

    private String removerAspasEnv(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    private Map<String, Object> montarRequisicaoOpenAI(String filename, String base64Pdf) throws IOException {
        Map<String, Object> filePart = new LinkedHashMap<>();
        filePart.put("type", "input_file");
        filePart.put("filename", filename != null && !filename.isBlank() ? filename : "contrato-social.pdf");
        filePart.put("file_data", formatarPdfBase64ParaOpenAI(base64Pdf));

        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("type", "input_text");
        textPart.put("text", promptLeituraOpenAI());

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", List.of(filePart, textPart));

        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", modeloOpenAI());
        requestBody.put("instructions",
            "Você é um analisador de Contrato Social para Vigilância Sanitária. " +
            "Extraia apenas dados visíveis no documento. Não invente valores ausentes.");
        requestBody.put("input", List.of(message));
        requestBody.put("text", Map.of("format", schemaResultadoOpenAI()));
        requestBody.put("max_output_tokens", 1600);
        requestBody.put("store", false);
        return requestBody;
    }

    private String formatarPdfBase64ParaOpenAI(String base64Pdf) {
        return base64Pdf != null && base64Pdf.startsWith("data:")
            ? base64Pdf
            : PDF_DATA_URL_PREFIX + base64Pdf;
    }

    private String promptLeituraOpenAI() {
        return """
            O PDFBox já foi executado neste PDF e não conseguiu extrair texto suficiente.
            Leia o documento enviado, procurando os mesmos dados usados no validador PDFBox.

            Retorne JSON conforme o schema. Regras:
            - dataUltimaAlteracao deve ficar em dd/MM/yyyy quando identificada; caso contrário null.
            - atividadeEncontrada deve resumir o objeto social/atividade principal encontrada; caso contrário null.
            - cnaeEncontrado deve conter o CNAE encontrado; caso contrário null.
            - termosFarmaEncontrados deve listar termos visíveis relacionados a farmácia de manipulação.
            - isUltimaVersao deve ser true apenas se houver data, alteração contratual, consolidação ou indicação semelhante.
            - atividadeCompativel deve ser true apenas se o documento indicar atividade compatível com farmácia de manipulação.
            - erros deve conter problemas impeditivos; alertas deve conter incertezas ou campos não encontrados.
            - resumoDocumento deve explicar objetivamente o que foi encontrado no documento.
            - Não use conhecimento externo; use somente o conteúdo do PDF.
            """;
    }

    private Map<String, Object> schemaResultadoOpenAI() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("valido", Map.of("type", "boolean"));
        properties.put("isUltimaVersao", Map.of("type", "boolean"));
        properties.put("atividadeCompativel", Map.of("type", "boolean"));
        properties.put("dataUltimaAlteracao", nullableStringSchema());
        properties.put("atividadeEncontrada", nullableStringSchema());
        properties.put("cnaeEncontrado", nullableStringSchema());
        properties.put("termosFarmaEncontrados", arrayStringSchema());
        properties.put("alertas", arrayStringSchema());
        properties.put("erros", arrayStringSchema());
        properties.put("resumoDocumento", Map.of("type", "string"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of(
            "valido",
            "isUltimaVersao",
            "atividadeCompativel",
            "dataUltimaAlteracao",
            "atividadeEncontrada",
            "cnaeEncontrado",
            "termosFarmaEncontrados",
            "alertas",
            "erros",
            "resumoDocumento"
        ));
        schema.put("additionalProperties", false);

        Map<String, Object> format = new LinkedHashMap<>();
        format.put("type", "json_schema");
        format.put("name", "contrato_social_validacao");
        format.put("strict", true);
        format.put("schema", schema);
        return format;
    }

    private Map<String, Object> nullableStringSchema() {
        return Map.of("anyOf", List.of(
            Map.of("type", "string"),
            Map.of("type", "null")
        ));
    }

    private Map<String, Object> arrayStringSchema() {
        return Map.of(
            "type", "array",
            "items", Map.of("type", "string")
        );
    }

    private String extrairTextoDaRespostaOpenAI(JsonNode root) {
        JsonNode outputText = root.get("output_text");
        if (outputText != null && outputText.isTextual()) {
            return outputText.asText();
        }

        JsonNode output = root.get("output");
        if (output != null && output.isArray()) {
            for (JsonNode item : output) {
                JsonNode content = item.get("content");
                if (content == null || !content.isArray()) continue;

                for (JsonNode part : content) {
                    JsonNode text = part.get("text");
                    if (text != null && text.isTextual()) {
                        return text.asText();
                    }
                    JsonNode refusal = part.get("refusal");
                    if (refusal != null && refusal.isTextual()) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private String textoOuNull(JsonNode node) {
        if (node == null || node.isNull()) return null;
        String value = node.asText();
        return value == null || value.isBlank() ? null : value;
    }

    private List<String> listaStrings(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText());
            }
        }
        return values;
    }

    private String resumir(String value, int maxLength) {
        if (value == null) return "";
        String singleLine = value.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= maxLength
            ? singleLine
            : singleLine.substring(0, maxLength) + "...";
    }

    private record ResultadoOpenAI(
        boolean valido,
        boolean isUltimaVersao,
        boolean atividadeCompativel,
        String dataUltimaAlteracao,
        String atividadeEncontrada,
        String cnaeEncontrado,
        List<String> termosFarmaEncontrados,
        List<String> alertas,
        List<String> erros,
        String resumoDocumento
    ) {}

    // ── Extração de metadados ────────────────────────────────────────────────

    private MetadadosPdf extrairMetadados(PDDocument doc) {
        PDDocumentInformation info = doc.getDocumentInformation();
        return new MetadadosPdf(
            info.getTitle()    != null ? info.getTitle()    : "(sem título)",
            info.getAuthor()   != null ? info.getAuthor()   : "(sem autor)",
            info.getCreator()  != null ? info.getCreator()  : "(sem criador)",
            info.getCreationDate() != null
                ? info.getCreationDate().toInstant().toString().substring(0, 10) : "(sem data)",
            info.getModificationDate() != null
                ? info.getModificationDate().toInstant().toString().substring(0, 10) : "(sem data)",
            doc.getNumberOfPages()
        );
    }

    // ── Detecção de última alteração ─────────────────────────────────────────

    private String detectarUltimaAlteracao(String texto, List<String> alertas) {
        String textoLower = texto.toLowerCase();
        List<LocalDate> datas = new ArrayList<>();

        // Procura por termos que indicam alteração
        for (Pattern p : PADROES_DATA) {
            Matcher m = p.matcher(textoLower);
            while (m.find()) {
                LocalDate data = parsarData(m);
                if (data != null) datas.add(data);
            }
        }

        if (datas.isEmpty()) {
            alertas.add("Não foi possível identificar a data de última alteração contratual.");
            return null;
        }

        // Retorna a data mais recente encontrada
        LocalDate maisRecente = datas.stream().max(LocalDate::compareTo).orElse(null);
        if (maisRecente == null) return null;

        // Alerta se a versão parece antiga (mais de 5 anos)
        if (maisRecente.isBefore(LocalDate.now().minusYears(5))) {
            alertas.add("⚠ A última alteração encontrada é de " + maisRecente +
                " — verifique se esta é realmente a versão mais atual do contrato.");
        }

        return maisRecente.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
    }

    private LocalDate parsarData(Matcher m) {
        Map<String, Integer> meses = Map.ofEntries(
            Map.entry("janeiro",1), Map.entry("fevereiro",2),
            Map.entry("março",3),   Map.entry("marco",3),
            Map.entry("abril",4),   Map.entry("maio",5),
            Map.entry("junho",6),   Map.entry("julho",7),
            Map.entry("agosto",8),  Map.entry("setembro",9),
            Map.entry("outubro",10),Map.entry("novembro",11),
            Map.entry("dezembro",12)
        );

        try {
            String grupo1 = m.group(1);
            String grupo2 = m.group(2);
            String grupo3 = m.groupCount() >= 3 ? m.group(3) : null;

            // Formato dd/MM/yyyy
            if (grupo1.matches("\\d+") && grupo2.matches("\\d+") && grupo3 != null && grupo3.matches("\\d{4}")) {
                return LocalDate.of(Integer.parseInt(grupo3),
                    Integer.parseInt(grupo2), Integer.parseInt(grupo1));
            }

            // Formato "15 de março de 2024"
            if (grupo2 != null && meses.containsKey(grupo2.toLowerCase()) && grupo3 != null) {
                return LocalDate.of(Integer.parseInt(grupo3),
                    meses.get(grupo2.toLowerCase()), Integer.parseInt(grupo1));
            }
        } catch (DateTimeException | IllegalArgumentException ignored) {}

        return null;
    }

    // ── Verificação de última versão ─────────────────────────────────────────

    private boolean verificarUltimaVersao(String texto, String dataAlteracao, List<String> alertas) {
        String textoLower = texto.toLowerCase();

        // Termos que indicam consolidação/última versão
        boolean temConsolidacao =
            textoLower.contains("consolidado") ||
            textoLower.contains("versão consolidada") ||
            textoLower.contains("ultima alteracao") ||
            textoLower.contains("última alteração") ||
            textoLower.contains("4ª alteração") || textoLower.contains("quinta alteração") ||
            textoLower.contains("alteração contratual");

        // Verifica se há referência a número de alteração (ex.: "3ª Alteração")
        Pattern altNumPat = Pattern.compile("(\\d+)[ªaº°]\\s+(?:alterac[aã]o|modific)", Pattern.CASE_INSENSITIVE);
        Matcher altM = altNumPat.matcher(textoLower);
        int maxAlteracao = 0;
        while (altM.find()) {
            try { maxAlteracao = Math.max(maxAlteracao, Integer.parseInt(altM.group(1))); }
            catch (NumberFormatException ignored) {}
        }
        if (maxAlteracao > 0) {
            alertas.add("ℹ Documento menciona " + maxAlteracao +
                "ª alteração — confirme que não há alterações posteriores não incluídas.");
        }

        if (dataAlteracao == null && !temConsolidacao) {
            alertas.add("⚠ Não foi possível confirmar que este é o contrato na versão mais atual.");
            return false;
        }

        return true;
    }

    // ── Verificação de atividade compatível ───────────────────────────────────

    private boolean verificarCompatibilidade(String texto, List<String> termosFarma,
                                              String cnae, List<String> alertas, List<String> erros) {
        String textoLower = texto.toLowerCase();

        // Verifica atividades incompatíveis
        for (String inc : TERMOS_INCOMPATIVEIS) {
            if (textoLower.contains(inc.toLowerCase())) {
                erros.add("✗ Atividade incompatível encontrada: \"" + inc + "\"");
            }
        }

        // CNAE compatível
        if (cnae != null) {
            boolean cnaeOk = CNAE_FARMA.stream().anyMatch(c -> cnae.replaceAll("[^0-9/]","").contains(c.replaceAll("[^0-9/]","")));
            if (!cnaeOk) {
                alertas.add("⚠ CNAE encontrado (" + cnae + ") não corresponde aos CNAEs típicos de farmácia de manipulação.");
            }
        } else {
            alertas.add("ℹ CNAE não identificado no documento — verifique manualmente.");
        }

        if (termosFarma.isEmpty()) {
            erros.add("✗ Nenhum termo relacionado à farmácia de manipulação foi encontrado no objeto social.");
            return false;
        }

        return erros.isEmpty();
    }

    private List<String> detectarTermosFarmacia(String texto) {
        String textoLower = texto.toLowerCase();
        List<String> encontrados = new ArrayList<>();
        for (String termo : TERMOS_ATIVIDADE_FARMA) {
            if (textoLower.contains(termo.toLowerCase())) {
                encontrados.add(termo);
            }
        }
        return encontrados;
    }

    private String extrairAtividade(String texto) {
        // Tenta localizar o "objeto social" ou "atividade principal"
        Pattern p = Pattern.compile(
            "(?:objeto social|atividade principal|ramo de atividade|tem por objeto)[:\\s]+([^.\\n]{20,300})",
            Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(texto);
        if (m.find()) return m.group(1).trim().replaceAll("\\s+", " ");

        // Fallback: busca parágrafo que contém termos de farmácia
        for (String linha : texto.split("\n")) {
            String l = linha.toLowerCase();
            if (l.contains("farmac") || l.contains("manipul") || l.contains("magistral")) {
                return linha.trim();
            }
        }
        return null;
    }

    private String extrairCnae(String texto) {
        Pattern p = Pattern.compile(
            "CNAE[:\\s]+([0-9]{4}[-.]?[0-9]/[0-9]{2}|[0-9]{7})",
            Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(texto);
        if (m.find()) return m.group(1).trim();
        return null;
    }
}
