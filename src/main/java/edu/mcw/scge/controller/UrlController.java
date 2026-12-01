package edu.mcw.scge.controller;

import edu.mcw.scge.datamodel.Alias;
import edu.mcw.scge.datamodel.ClinicalTrialAdditionalInfo;
import edu.mcw.scge.datamodel.ClinicalTrialRecord;
import edu.mcw.scge.datamodel.Definition;
import edu.mcw.scge.dao.implementation.DefinitionDAO;
import edu.mcw.scge.reader.UrlDocumentReader;
import edu.mcw.scge.service.TrialSummaryBuilder;
import edu.mcw.scge.service.TrialTextBuilder;
import edu.mcw.scge.service.ChunkLabeler;
import edu.mcw.scge.service.DocumentPreprocessor;
import edu.mcw.scge.services.SCGEContext;
import edu.mcw.scge.repository.DocumentEmbeddingOpenAIRepository;
import edu.mcw.scge.model.DocumentEmbeddingOpenAI;
import edu.mcw.scge.dao.DataSourceFactory;
import edu.mcw.scge.dao.implementation.ClinicalTrailDAO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.tika.parser.ocr.TesseractOCRParser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class UrlController {
    private static final Logger LOG = LoggerFactory.getLogger(UrlController.class);
    private static final String TRIAL_FILE_PREFIX = "CLINICAL TRIAL: ";
    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of("pdf", "docx", "doc", "md", "txt");
    // Documents with less extractable text than this are skipped as scanned images
    private static final int MIN_DOCUMENT_TEXT = 500;
    // Pages with less extracted text than this are skipped (empty, broken or placeholder pages)
    private static final int MIN_PAGE_TEXT = 300;
    // Part of every document's content hash; change it when document reading or chunking changes
    // so that unchanged files are read and embedded again
    private static final String DOCUMENT_PROCESSING_VERSION = "1";
    // Glossary built from the platform's definitions table, shown in the Trial Browser's Glossary
    public static final String GLOSSARY_NAME = "SCGE Platform Glossary";
    // SCGE Platform paths that need no login (scge-platform-web SecurityConfiguration)
    private static final List<String> PUBLIC_PLATFORM_PAGES = List.of("/home", "/privacy", "/data/", "/public/documents/");
    private static final List<String> PUBLIC_PLATFORM_DOCUMENTS = List.of("/public/download/", "/forms_public/");
    // Public platform pages not crawled: trial search and trial reports (trials are loaded from
    // the database), the feedback form, and the definitions JSON (loaded as the glossary)
    private static final List<String> SKIPPED_PLATFORM_PAGES = List.of("/data/search", "/data/report/clinicalTrials",
            "/data/feedback", "/data/definitions");
    private static final int MAX_PLATFORM_PAGES = 2000;
    // Two documents sharing at least this fraction of their text (word 5-grams, Jaccard) are the
    // same document in different files, e.g. another version of an FDA guidance; only the first is
    // embedded. Measured: same documents 0.83-1.0, different documents with shared boilerplate
    // (IND templates, M4E and its revision) at most 0.77.
    private static final double SAME_TEXT_SIMILARITY = 0.8;
    // Documents with fewer word 5-grams than this are not compared (no real text)
    private static final int MIN_SHINGLES_TO_COMPARE = 50;

    private final VectorStore openaiVectorStore;
    private final DocumentPreprocessor preprocessor;
    private final DocumentEmbeddingOpenAIRepository repository;
    private final String embeddingModelName;
    private final String embeddingDimensions;
    private final String platformBaseUrl;
    private final String pagesFile;
    private final String documentsFile;
    private final String documentsBaseUrl;
    // Host written into stored source links (this server; the chat app shows them on its own server)
    private final String publicBaseUrl;
    private final String documentsDir;
    // Chat app's /document-list, listing the files in /assistant/docs
    private final String documentsListUrl;
    // Scanned PDFs are read with OCR when Tesseract is installed
    private final boolean ocrAvailable;
    // Public pages and documents found by crawling the SCGE Platform (read once per run)
    private PlatformContent platformContent;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    // Dry run: read everything and report what would change, without calling OpenAI or changing the database
    private boolean dryRun;
    private final double embeddingPricePerMillionTokens;
    private final TokenCountEstimator tokenCounter = new JTokkitTokenCountEstimator();
    private int sourcesEmbedded;
    private int chunksEmbedded;
    private long tokensEmbedded;
    private int sourcesRemoved;
    private int chunksRemoved;

    public UrlController(@Qualifier("openaiVectorStore") VectorStore openaiVectorStore,
                         DocumentPreprocessor preprocessor,
                         DocumentEmbeddingOpenAIRepository repository,
                         @Value("${spring.ai.openai.embedding.options.model:text-embedding-ada-002}") String embeddingModelName,
                         @Value("${spring.ai.openai.embedding.options.dimensions:}") String embeddingDimensions,
                         @Value("${pipeline.platform-base-url:}") String platformBaseUrl,
                         @Value("${pipeline.pages-file:}") String pagesFile,
                         @Value("${pipeline.documents-file:}") String documentsFile,
                         @Value("${pipeline.documents-base-url:}") String documentsBaseUrl,
                         @Value("${pipeline.public-base-url:}") String publicBaseUrl,
                         @Value("${pipeline.documents-dir:}") String documentsDir,
                         @Value("${pipeline.documents-list-url:}") String documentsListUrl,
                         @Value("${pipeline.dry-run:false}") boolean dryRun,
                         @Value("${pipeline.embedding-price-per-million-tokens:0.13}") double embeddingPricePerMillionTokens){
        this.openaiVectorStore = openaiVectorStore;
        this.preprocessor = preprocessor;
        this.repository = repository;
        this.embeddingModelName = embeddingModelName;
        this.embeddingDimensions = embeddingDimensions;
        ServerSites defaults = ServerSites.forThisServer();
        this.platformBaseUrl = setting(platformBaseUrl, defaults == null ? null : defaults.platform, "pipeline.platform-base-url");
        this.documentsBaseUrl = setting(documentsBaseUrl, defaults == null ? null : defaults.documents, "pipeline.documents-base-url");
        this.publicBaseUrl = setting(publicBaseUrl, defaults == null ? null : defaults.publicSite, "pipeline.public-base-url");
        LOG.info("Server: {}. SCGE Platform pages are read from {}, documents from {}; stored links use {}",
                defaults == null ? "unknown (explicit settings)" : defaults.name,
                this.platformBaseUrl, this.documentsBaseUrl, this.publicBaseUrl);
        this.pagesFile = pagesFile;
        this.documentsFile = documentsFile;
        this.documentsDir = documentsDir;
        // The chat app serves /docs and /document-list from the same context
        this.documentsListUrl = !documentsListUrl.isBlank() ? documentsListUrl.trim()
                : this.documentsBaseUrl.endsWith("/docs")
                        ? this.documentsBaseUrl.substring(0, this.documentsBaseUrl.length() - "/docs".length()) + "/document-list"
                        : "";
        this.ocrAvailable = tesseractInstalled();
        LOG.info("Discovery: documents list {}. OCR for scanned PDFs: {}",
                this.documentsListUrl.isEmpty() ? "off" : this.documentsListUrl,
                ocrAvailable ? "on (Tesseract)" : "off (Tesseract is not installed - scanned PDFs are skipped)");
        this.dryRun = dryRun;
        this.embeddingPricePerMillionTokens = embeddingPricePerMillionTokens;
    }

    private static boolean tesseractInstalled() {
        try {
            return new TesseractOCRParser().hasTesseract();
        } catch (Exception | LinkageError e) {
            LOG.warn("Could not check for Tesseract", e);
            return false;
        }
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    /**
     * Totals for the whole run: what was (or, in a dry run, would be) embedded and removed,
     * with the estimated OpenAI embedding cost.
     */
    public void logTotals() {
        String verb = dryRun ? "Would embed" : "Embedded";
        LOG.info("{} {} sources: {} chunks, about {} tokens, estimated cost ${} ({} at ${} per million tokens)",
                verb, sourcesEmbedded, chunksEmbedded, tokensEmbedded,
                String.format("%.2f", tokensEmbedded / 1_000_000.0 * embeddingPricePerMillionTokens),
                embeddingModelName, embeddingPricePerMillionTokens);
        LOG.info("{} {} sources ({} chunks)", dryRun ? "Would remove" : "Removed", sourcesRemoved, chunksRemoved);
        if (dryRun) {
            LOG.info("DRY RUN - nothing was sent to OpenAI and the database was not changed");
        }
    }

    private void countEmbedded(int chunks, long tokens) {
        sourcesEmbedded++;
        chunksEmbedded += chunks;
        tokensEmbedded += tokens;
    }

    /**
     * Delete a source that is no longer wanted (kept in a dry run).
     */
    private void removeSource(String fileName, List<DocumentEmbeddingOpenAI> rows) {
        sourcesRemoved++;
        chunksRemoved += rows.size();
        if (dryRun) {
            LOG.info("Would remove {} ({} chunks)", fileName, rows.size());
        } else {
            repository.deleteAll(rows);
        }
    }

    /**
     * Sites each SCGE server reads from and links to: dev reads and links dev, stage reads and
     * links stage. Nothing uses production; stage's database is copied to production, and the
     * chat app shows SCGE links on the server it runs on. Any other machine must set the
     * pipeline.*-base-url settings.
     */
    private record ServerSites(String name, String platform, String documents, String publicSite) {
        static ServerSites forThisServer() {
            boolean production = false;
            try {
                production = SCGEContext.isProduction();
            } catch (Exception e) {
                LOG.warn("Could not determine which SCGE server this is", e);
            }
            if (production) {
                throw new IllegalStateException("The pipeline does not run on production: it runs on stage,"
                        + " whose rag database is copied to production");
            }
            try {
                if (SCGEContext.isTest()) {
                    return new ServerSites("stage", "https://stage.scge.mcw.edu",
                            "https://stage.scge.mcw.edu/assistant/docs", "https://stage.scge.mcw.edu");
                }
                if (SCGEContext.isDev()) {
                    return new ServerSites("dev", "https://dev.scge.mcw.edu",
                            "https://dev.scge.mcw.edu/assistant/docs", "https://dev.scge.mcw.edu");
                }
            } catch (Exception e) {
                LOG.warn("Could not determine which SCGE server this is", e);
            }
            return null;
        }
    }

    private static String setting(String configured, String serverDefault, String property) {
        String value = configured.isBlank() ? serverDefault : configured;
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Unknown server: set " + property
                    + " (and the other pipeline.*-base-url settings) in application.properties");
        }
        return value.replaceAll("/+$", "");
    }

    public void loadClinicalTrials() {
        LOG.info("Starting clinical trials loading process (embedding model: {})", embeddingModelName);

        try {
            // Get NCT IDs from the platform database of this server (scgeplatformDataSource in default_db.xml)
            DataSource platformDS = DataSourceFactory.getInstance().getScgePlatformDataSource();
            ClinicalTrailDAO dao = new ClinicalTrailDAO(platformDS);
            // Only Active records are published in the SCGE Trial Browser
            List<String> nctIds = dao.getNctIdsByRecordStatus("Active");
            LOG.info("Retrieved {} Active NCT IDs from scgeplatform database", nctIds.size());

            Set<String> trialIds = new TreeSet<>();
            for (String nctId : nctIds) {
                if (nctId == null || nctId.trim().isEmpty()) {
                    LOG.warn("Skipping empty nctId");
                    continue;
                }
                trialIds.add(nctId.trim());
            }

            // Trial text is built from the database records, not the report web page
            Map<String, ClinicalTrialRecord> records = new HashMap<>();
            for (ClinicalTrialRecord record : dao.getAllClinicalTrailRecords()) {
                if (record.getNctId() != null && trialIds.contains(record.getNctId().trim())) {
                    records.put(record.getNctId().trim(), record.formatRecordValue(record));
                }
            }

            List<String> added = new ArrayList<>();
            List<String> updated = new ArrayList<>();
            List<String> unchanged = new ArrayList<>();
            List<String> failed = new ArrayList<>();

            for (String nctId : trialIds) {
                try {
                    LOG.info("Processing trial: {}", nctId);
                    ClinicalTrialRecord record = records.get(nctId);
                    if (record == null) {
                        failed.add(nctId);
                        LOG.error("No record found for trial: {} (existing entries kept)", nctId);
                        continue;
                    }

                    List<String> aliases = dao.getAliases(nctId, "compound").stream()
                            .map(Alias::getAlias).filter(Objects::nonNull).collect(Collectors.toList());
                    List<String> fdaDesignations = dao.getAdditionalInfo(nctId, "fda_designation").stream()
                            .map(ClinicalTrialAdditionalInfo::getPropertyValue).filter(Objects::nonNull)
                            .collect(Collectors.toList());
                    String text = TrialTextBuilder.build(record, aliases, fdaDesignations,
                            dao.getExtLinksByNctIdSorted(nctId));

                    Map<String, Object> metadata = new HashMap<>();
                    metadata.put("filename", TRIAL_FILE_PREFIX + nctId);
                    List<Document> chunks = splitAndLabel(List.of(new Document(text, metadata)));

                    switch (replaceSource(TRIAL_FILE_PREFIX + nctId, chunks)) {
                        case ADDED -> added.add(nctId);
                        case UPDATED -> updated.add(nctId);
                        case UNCHANGED -> unchanged.add(nctId);
                    }

                } catch (Exception e) {
                    failed.add(nctId);
                    LOG.error("Exception processing trial: {} (existing entries kept)", nctId, e);
                }
            }

            List<String> removed = removeDeletedTrials(trialIds);
            loadTrialSummary(new ArrayList<>(records.values()));

            LOG.info("Clinical trials processing complete. Active trials: {}, Added: {}, Updated: {}, Unchanged: {}, Failed: {}, Removed (no longer Active): {}",
                    trialIds.size(), added.size(), updated.size(), unchanged.size(), failed.size(), removed.size());
            LOG.info("Added trials: {}", added);
            LOG.info("Updated trials: {}", updated);
            LOG.info("Failed trials: {}", failed);
            LOG.info("Removed trials: {}", removed);

        } catch (Exception e) {
            LOG.error("Error during clinical trials loading", e);
            throw new RuntimeException("Failed to load clinical trials: " + e.getMessage(), e);
        }
    }

    private enum LoadResult { ADDED, UPDATED, UNCHANGED }

    /**
     * Embed the public SCGE pages listed in site-pages.txt (or pipeline.pages-file) and the pages
     * public SCGE Platform pages found by crawling the platform. Pages are stored as "name:url" so
     * the chatbot cites them by URL; pages found by the crawl are named after their title.
     *
     * @return the file names of the pages to keep, or null if the list or platform could not be
     * read (nothing is then removed)
     */
    public Set<String> loadSitePages() {
        SourceList list;
        try {
            list = readSourceList(pagesFile, "site-pages.txt");
        } catch (Exception e) {
            LOG.error("Could not read the page list - site pages skipped", e);
            return null;
        }
        List<Source> pages = new ArrayList<>(list.sources());
        boolean complete = true;
        complete = addDiscovered("SCGE Platform", () -> crawlPlatform().pages(), pages, list);
        LOG.info("Loading {} site pages", pages.size());

        List<String> storedFileNames = repository.findDistinctFileNames();
        Set<String> listed = new HashSet<>();
        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        for (Source page : pages) {
            String url = page.url();
            // Listed pages keep what is stored if they fail; found pages are matched by link
            if (page.name() != null) {
                listed.add(page.name() + ":" + page.link());
            } else {
                storedFileNames.stream().filter(name -> name != null && name.endsWith(":" + page.link()))
                        .forEach(listed::add);
            }
            try {
                List<Document> content = fetchPage(url);
                if (content == null) {
                    failed.add(url);
                    continue;
                }
                String fileName = (page.name() != null ? page.name() : pageName(content, url)) + ":" + page.link();
                listed.add(fileName);
                switch (replaceSource(fileName, chunksFor(content, fileName))) {
                    case ADDED -> added.add(url);
                    case UPDATED -> updated.add(url);
                    case UNCHANGED -> unchanged.add(url);
                }
            } catch (Exception e) {
                failed.add(url);
                LOG.error("Exception loading page: {} (existing entries kept)", url, e);
            }
        }

        LOG.info("Site pages complete. Pages: {}, Added: {}, Updated: {}, Unchanged: {}, Failed: {}",
                pages.size(), added.size(), updated.size(), unchanged.size(), failed.size());
        LOG.info("Failed pages: {}", failed);
        return complete ? listed : null;
    }

    /** A page or document to load: the URL to read, the source name (null: use the page title) and the link to store. */
    private record Source(String url, String name, String link) {}

    /** The sources of a list file and the URLs it excludes from discovery ("! URL" lines). */
    private record SourceList(List<Source> sources, Set<String> excluded) {}

    @FunctionalInterface
    private interface Discovery {
        List<Source> find() throws Exception;
    }

    /**
     * Add the sources a discovery finds that are not already in the list or excluded.
     *
     * @return false if the discovery failed
     */
    private boolean addDiscovered(String what, Discovery discovery, List<Source> sources, SourceList list) {
        Set<String> known = new HashSet<>(list.excluded());
        for (Source source : sources) {
            known.add(normalizeUrl(source.url()));
            known.add(normalizeUrl(source.link()));
        }
        try {
            List<Source> found = new ArrayList<>();
            for (Source source : discovery.find()) {
                String url = normalizeUrl(source.url());
                String link = normalizeUrl(source.link());
                if (!known.contains(url) && !known.contains(link)) {
                    known.add(url);
                    known.add(link);
                    found.add(source);
                }
            }
            sources.addAll(found);
            LOG.info("Found {} sources in the {} that are not in the list: {}", found.size(), what,
                    found.stream().map(Source::url).collect(Collectors.toList()));
            return true;
        } catch (Exception e) {
            LOG.error("Could not read the {} - only listed sources are loaded and nothing is removed", what, e);
            return false;
        }
    }

    /** Public pages and documents found on the SCGE Platform. */
    private record PlatformContent(List<Source> pages, List<Source> documents) {}

    /**
     * Crawl the public part of this server's SCGE Platform, starting from the home page and the
     * platform pages in the page list. Only paths that need no login are followed, and a page
     * that redirects to the login is skipped. Linked downloads (IND templates, forms, regulatory
     * documents) and documents on other sites (FDA and ICH guidance) are collected as documents.
     */
    private synchronized PlatformContent crawlPlatform() throws IOException, InterruptedException {
        if (platformContent != null) {
            return platformContent;
        }
        String root = platformBaseUrl + "/platform";
        Deque<String> queue = new ArrayDeque<>();
        queue.add(root + "/home");
        for (Source listed : readSourceList(pagesFile, "site-pages.txt").sources()) {
            if (listed.url().startsWith(root + "/")) {
                queue.add(listed.url());
            }
        }

        Set<String> seen = new HashSet<>();
        List<Source> pages = new ArrayList<>();
        Map<String, Source> documents = new LinkedHashMap<>();
        while (!queue.isEmpty() && seen.size() < MAX_PLATFORM_PAGES) {
            String url = queue.poll();
            if (!seen.add(normalizeUrl(url))) {
                continue;
            }
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(1)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            if (response.statusCode() != 200 || !response.uri().toString().startsWith(root + "/")
                    || response.uri().getPath().contains("/login") || !contentType.contains("html")) {
                LOG.info("Not a public SCGE Platform page, skipped: {} (HTTP {}, {})", url, response.statusCode(), response.uri());
                continue;
            }
            pages.add(new Source(url, null, publicLink(url)));

            for (Element anchor : Jsoup.parse(response.body(), url).select("a[href]")) {
                String href = anchor.absUrl("href").replaceAll("#.*$", "");
                if (!href.startsWith(root + "/")) {
                    // Documents on other sites (FDA and ICH guidance, forms) that the platform links to
                    if (isOutsideDocument(href)) {
                        String documentUrl = encodeUrl(href);
                        String key = normalizeUrl(documentUrl);
                        String text = anchor.text().replaceAll("\\s+", " ").trim();
                        String name = text.isEmpty() || text.contains(":http") ? outsideDocumentName(documentUrl)
                                : text.length() > 200 ? text.substring(0, 200).trim() : text;
                        Source existing = documents.get(key);
                        // A link with text names the document better than one without
                        if (existing == null || (existing.name().equals(outsideDocumentName(documentUrl)) && !text.isEmpty())) {
                            documents.put(key, new Source(documentUrl, name, documentUrl));
                        }
                    }
                    continue;
                }
                String path = href.substring(root.length());
                if (startsWithAny(path, PUBLIC_PLATFORM_DOCUMENTS)) {
                    String documentUrl = encodeUrl(href);
                    String name = platformDocumentName(documentUrl);
                    if (name != null) {
                        // The same file is linked with and without quotes around parameters
                        documents.putIfAbsent(normalizeUrl(documentUrl).replace("'", ""),
                                new Source(documentUrl, name, publicLink(documentUrl)));
                    }
                } else if (!path.contains("?") && startsWithAny(path, PUBLIC_PLATFORM_PAGES)
                        && !startsWithAny(path, SKIPPED_PLATFORM_PAGES)) {
                    queue.add(encodeUrl(href));
                }
            }
        }
        if (!queue.isEmpty()) {
            LOG.warn("Stopped crawling the SCGE Platform after {} pages", MAX_PLATFORM_PAGES);
        }
        platformContent = new PlatformContent(pages, new ArrayList<>(documents.values()));
        LOG.info("SCGE Platform: {} public pages, {} documents", pages.size(), documents.size());
        return platformContent;
    }

    /**
     * A link to a document file on another site: a PDF or Word file, or an FDA-style
     * ".../download" link.
     */
    private static boolean isOutsideDocument(String url) {
        try {
            URI uri = URI.create(encodeUrl(url));
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase();
            return (uri.getScheme() != null && uri.getScheme().startsWith("http")) && !host.endsWith("scge.mcw.edu")
                    && (path.endsWith(".pdf") || path.endsWith(".docx") || path.endsWith(".doc") || path.endsWith("/download"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Name of an outside document linked without text: its file name, or its URL.
     */
    private static String outsideDocumentName(String url) {
        String path = URI.create(url).getPath();
        String file = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), StandardCharsets.UTF_8);
        return file.contains(".") ? stripExtension(file) : url;
    }

    private static boolean startsWithAny(String path, List<String> prefixes) {
        return prefixes.stream().anyMatch(path::startsWith);
    }

    /**
     * Name of a linked platform document (its file name without extension), or null if it is not
     * a document type that is embedded.
     */
    private static String platformDocumentName(String url) {
        String decoded = normalizeUrl(url);
        String file;
        int param = Math.max(decoded.indexOf("filename="), decoded.indexOf("documentName="));
        if (param >= 0) {
            file = decoded.substring(decoded.indexOf('=', param) + 1).replaceAll("&.*$", "").replace("'", "").trim();
        } else {
            file = decoded.substring(decoded.lastIndexOf('/') + 1).replaceAll("\\?.*$", "");
        }
        String extension = file.contains(".") ? file.substring(file.lastIndexOf('.') + 1).toLowerCase() : "";
        return DOCUMENT_EXTENSIONS.contains(extension) && !extension.equals("md") ? stripExtension(file) : null;
    }

    /**
     * Embed the glossary of the SCGE Platform (definitions table) as one source, cited by the
     * Trial Browser, where the glossary is shown.
     *
     * @return the glossary's file name, or null if it could not be loaded
     */
    public String loadGlossary() {
        try {
            List<Definition> definitions = new DefinitionDAO().getAllDefinitions();
            if (definitions.isEmpty()) {
                LOG.warn("No definitions in the SCGE Platform database - glossary skipped");
                return null;
            }
            Map<String, StringBuilder> byField = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Definition definition : definitions) {
                String term = definition.getTerm() == null ? "" : definition.getTerm().trim();
                String text = definition.getDefinition() == null ? "" : definition.getDefinition().trim();
                if (term.isEmpty() || text.isEmpty()) {
                    continue;
                }
                String field = definition.getField() == null || definition.getField().isBlank()
                        ? "General" : definition.getField().trim();
                byField.computeIfAbsent(field, f -> new StringBuilder())
                        .append("- ").append(term).append(" (").append(field).append("): ").append(text).append("\n");
            }
            StringBuilder glossary = new StringBuilder(
                    "Glossary of terms used in the SCGE Platform Gene Therapy Trial Browser.\n");
            byField.forEach((field, terms) -> glossary.append("\n").append(field).append(":\n").append(terms));

            String fileName = GLOSSARY_NAME + ":" + publicBaseUrl + "/platform/data/search/ClinicalTrial";
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("filename", fileName);
            LoadResult result = replaceSource(fileName, splitAndLabel(List.of(new Document(glossary.toString(), metadata))));
            LOG.info("Glossary: {} definitions, {}", definitions.size(), result);

            for (String stored : repository.findDistinctFileNames()) {
                if (stored != null && stored.startsWith(GLOSSARY_NAME + ":") && !stored.equals(fileName)) {
                    removeSource(stored, repository.findByFileName(stored));
                }
            }
            return fileName;
        } catch (Exception e) {
            LOG.error("Failed to load the glossary (existing entries kept)", e);
            return null;
        }
    }

    /**
     * Documents linked from this server's public regulatory documents page.
     */
    private List<Source> discoverRegulatoryDocuments() throws IOException, InterruptedException {
        String page = platformBaseUrl + "/platform/public/documents/regulatory";
        org.jsoup.nodes.Document html = Jsoup.parse(fetchText(page), page);
        Map<String, Source> found = new LinkedHashMap<>();
        for (Element link : html.select("a[href*=/public/download/regulatory]")) {
            String url = encodeUrl(link.absUrl("href"));
            String decoded = normalizeUrl(url);
            int param = decoded.indexOf("documentName=");
            if (param < 0) {
                continue;
            }
            String name = decoded.substring(param + "documentName=".length()).replace("'", "").trim();
            found.putIfAbsent(decoded, new Source(url, stripExtension(name), publicLink(url)));
        }
        return new ArrayList<>(found.values());
    }

    /**
     * Documents in the chat app's /assistant/docs folder, listed by its /document-list.
     */
    private List<Source> discoverFolderDocuments() throws IOException, InterruptedException {
        List<String> files = new ObjectMapper().readValue(fetchText(documentsListUrl), new TypeReference<List<String>>() {});
        // An empty folder is a setup problem (e.g. rag.documents-dir not set), not "no documents"
        if (files.isEmpty()) {
            throw new IOException("The documents folder is empty (" + documentsListUrl
                    + ") - check rag.documents-dir in the chat app");
        }
        List<Source> found = new ArrayList<>();
        for (String file : files) {
            String extension = file.contains(".") ? file.substring(file.lastIndexOf('.') + 1).toLowerCase() : "";
            // .md files are text copies of PDFs uploaded through the chat app
            if (!DOCUMENT_EXTENSIONS.contains(extension) || extension.equals("md")) {
                continue;
            }
            String url = documentsBaseUrl + "/" + URLEncoder.encode(file, StandardCharsets.UTF_8).replace("+", "%20");
            found.add(new Source(url, stripExtension(file), publicLink(url)));
        }
        return found;
    }

    /**
     * Word 5-grams of a document's chunks (labels removed), for comparing documents.
     */
    private static Set<Long> textShingles(List<String> chunks) {
        StringBuilder all = new StringBuilder();
        for (String chunk : chunks) {
            all.append(chunk.replaceFirst("^\\[[^\\n]*\\]\\s*", "")).append(' ');
        }
        String[] words = all.toString().toLowerCase().replaceAll("[^a-z0-9]+", " ").trim().split(" ");
        Set<Long> shingles = new HashSet<>();
        for (int i = 0; i + 5 <= words.length; i++) {
            long h = 1125899906842597L;
            for (int j = i; j < i + 5; j++) {
                for (int c = 0; c < words[j].length(); c++) {
                    h = 31 * h + words[j].charAt(c);
                }
                h = 31 * h + ' ';
            }
            shingles.add(h);
        }
        return shingles;
    }

    /**
     * The name of an earlier document with the same text, or null.
     */
    private static String sameText(Set<Long> text, Map<String, Set<Long>> earlier) {
        if (text.size() < MIN_SHINGLES_TO_COMPARE) {
            return null;
        }
        for (Map.Entry<String, Set<Long>> other : earlier.entrySet()) {
            Set<Long> otherText = other.getValue();
            int smaller = Math.min(text.size(), otherText.size());
            int larger = Math.max(text.size(), otherText.size());
            // Jaccard can not reach the threshold when the sizes differ too much
            if (otherText.size() < MIN_SHINGLES_TO_COMPARE || smaller < SAME_TEXT_SIMILARITY * larger) {
                continue;
            }
            Set<Long> small = text.size() <= otherText.size() ? text : otherText;
            Set<Long> big = small == text ? otherText : text;
            long shared = small.stream().filter(big::contains).count();
            double similarity = shared / (double) (text.size() + otherText.size() - shared);
            if (similarity >= SAME_TEXT_SIMILARITY) {
                return other.getKey() + " (" + Math.round(similarity * 100) + "% same text)";
            }
        }
        return null;
    }

    private String fetchText(String url) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(1)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " from " + url);
        }
        return response.body();
    }

    /**
     * Lines of "URL | name" from the given file, or from the classpath resource when no file is
     * configured, and "! URL" lines excluding a URL from discovery. {platform} and {docs} are read
     * from this server's sites (pipeline.platform-base-url, pipeline.documents-base-url) and
     * linked on pipeline.public-base-url.
     */
    private SourceList readSourceList(String file, String resource) throws IOException {
        List<String> lines;
        if (file.isBlank()) {
            try (InputStream in = new ClassPathResource(resource).getInputStream()) {
                lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            }
        } else {
            lines = Files.readAllLines(Path.of(file), StandardCharsets.UTF_8);
        }

        List<Source> sources = new ArrayList<>();
        Set<String> excluded = new HashSet<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            boolean exclude = trimmed.startsWith("!");
            if (exclude) {
                trimmed = trimmed.substring(1).trim();
            }
            int bar = trimmed.indexOf('|');
            String entry = (bar >= 0 ? trimmed.substring(0, bar) : trimmed).trim();
            String url = entry.replace("{platform}", platformBaseUrl + "/platform").replace("{docs}", documentsBaseUrl);
            // Link stored with the source (what the chatbot cites)
            String link = entry.replace("{platform}", publicBaseUrl + "/platform")
                    .replace("{docs}", publicBaseUrl + "/assistant/docs");
            if (exclude) {
                excluded.add(normalizeUrl(url));
                excluded.add(normalizeUrl(link));
                continue;
            }
            String name = bar >= 0 ? trimmed.substring(bar + 1).trim() : "";
            if (name.isEmpty() || name.contains(":http")) {
                name = link;
            }
            sources.add(new Source(url, name, link));
        }
        return new SourceList(sources, excluded);
    }

    /**
     * Link stored for a URL read from this server (pipeline.public-base-url, this server by default).
     */
    private String publicLink(String url) {
        if (url.startsWith(platformBaseUrl + "/platform")) {
            return publicBaseUrl + url.substring(platformBaseUrl.length());
        }
        if (url.startsWith(documentsBaseUrl + "/")) {
            return publicBaseUrl + "/assistant/docs" + url.substring(documentsBaseUrl.length());
        }
        return url;
    }

    /**
     * URL for comparing: decoded, https, without a trailing slash.
     */
    private static String normalizeUrl(String url) {
        String decoded;
        try {
            decoded = URLDecoder.decode(url.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            decoded = url;
        }
        decoded = decoded.trim().replaceFirst("^http://", "https://");
        while (decoded.endsWith("/")) {
            decoded = decoded.substring(0, decoded.length() - 1);
        }
        return decoded;
    }

    /**
     * Percent-encode characters that are not allowed in a URL (spaces, quotes, parentheses, commas),
     * leaving existing %XX escapes alone.
     */
    private static String encodeUrl(String url) {
        StringBuilder encoded = new StringBuilder();
        byte[] bytes = url.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            boolean escape = b == '%' && i + 2 < bytes.length
                    && Character.digit(bytes[i + 1], 16) >= 0 && Character.digit(bytes[i + 2], 16) >= 0;
            if (escape || (b < 128 && (Character.isLetterOrDigit(b) || "-._~:/?#[]@!$&*+;=".indexOf(b) >= 0))) {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(String.format("%02X", b));
            }
        }
        return encoded.toString();
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }


    /**
     * Download and embed the public documents listed in site-documents.txt (or
     * pipeline.documents-file), linked from the public regulatory documents page, and in the chat
     * app's /assistant/docs folder. Byte-identical files are embedded once, under the first name.
     * A file that has not changed since it was embedded is not read again. Documents are stored
     * as "name:url" so the chatbot cites them by URL.
     *
     * @return the file names of the documents to keep, or null if the list, the regulatory page or
     * the documents folder could not be read (nothing is then removed)
     */
    public Set<String> loadWebDocuments() {
        SourceList list;
        try {
            list = readSourceList(documentsFile, "site-documents.txt");
        } catch (Exception e) {
            LOG.error("Could not read the document list - documents skipped", e);
            return null;
        }
        List<Source> documents = new ArrayList<>(list.sources());
        boolean complete = addDiscovered("regulatory documents page", this::discoverRegulatoryDocuments, documents, list);
        complete &= addDiscovered("SCGE Platform", () -> crawlPlatform().documents(), documents, list);
        if (!documentsListUrl.isEmpty()) {
            complete &= addDiscovered("documents folder", this::discoverFolderDocuments, documents, list);
        }
        // Documents linked from the platform come first, so when the same document is also in
        // /assistant/docs the platform's (official) link is the one embedded and cited
        documents.sort(Comparator.comparingInt(d -> d.url().startsWith(documentsBaseUrl + "/") ? 1 : 0));
        LOG.info("Loading {} documents", documents.size());

        Set<String> listed = new HashSet<>();
        Map<String, String> firstNameByFileHash = new HashMap<>();
        Map<String, Set<Long>> textByName = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        List<String> duplicates = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        for (Source document : documents) {
            String url = document.url();
            String fileName = document.name() + ":" + document.link();
            try {
                HttpResponse<byte[]> response = http.send(
                        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(3)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200 || response.body().length == 0) {
                    listed.add(fileName);   // keep what is stored until the file is back
                    failed.add(document.name() + " (HTTP " + response.statusCode() + ")");
                    continue;
                }
                // A document link that now returns a web page (moved or removed file)
                if (response.headers().firstValue("Content-Type").orElse("").toLowerCase().startsWith("text/html")) {
                    listed.add(fileName);
                    failed.add(document.name() + " (web page, not a document)");
                    continue;
                }

                String fileHash = HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(response.body()));
                String firstName = firstNameByFileHash.putIfAbsent(fileHash, document.name());
                if (firstName != null) {
                    duplicates.add(document.name() + " = " + firstName);
                    continue;
                }

                String hash = documentHash(response.body());
                boolean stored = isStoredWithHash(fileName, hash);
                List<Document> chunks = null;
                List<String> texts;
                if (stored) {
                    texts = repository.findByFileName(fileName).stream()
                            .map(DocumentEmbeddingOpenAI::getChunk).collect(Collectors.toList());
                } else {
                    chunks = buildDocumentChunks(new ByteArrayResource(response.body()), fileName);
                    if (chunks == null) {
                        listed.add(fileName);
                        failed.add(document.name());
                        continue;
                    }
                    texts = chunks.stream().map(Document::getContent).collect(Collectors.toList());
                }

                // The same document in a different file (another version or copy) is embedded once;
                // a stored copy of it is removed with the unlisted sources
                Set<Long> text = textShingles(texts);
                String sameAs = sameText(text, textByName);
                if (sameAs != null) {
                    duplicates.add(document.name() + " ~ " + sameAs);
                    continue;
                }
                textByName.put(document.name(), text);
                listed.add(fileName);
                if (stored) {
                    unchanged.add(document.name());
                    continue;
                }
                switch (replaceSource(fileName, chunks, hash)) {
                    case ADDED -> added.add(document.name());
                    case UPDATED -> updated.add(document.name());
                    case UNCHANGED -> unchanged.add(document.name());
                }
            } catch (Exception e) {
                listed.add(fileName);
                failed.add(document.name());
                LOG.error("Exception loading document: {} (existing entries kept)", url, e);
            }
        }

        LOG.info("Documents complete. Documents: {}, Added: {}, Updated: {}, Unchanged: {}, Duplicates skipped: {}, Failed: {}",
                documents.size(), added.size(), updated.size(), unchanged.size(), duplicates.size(), failed.size());
        LOG.info("Duplicate documents (= same file, ~ same text; embedded under the first name): {}", duplicates);
        LOG.info("Failed documents: {}", failed);
        return complete ? listed : null;
    }

    /**
     * Remove pages and documents this pipeline loaded earlier that are no longer in either list.
     * Skipped when a list could not be read. Pages added by hand with Process URL have no
     * content hash and are left alone.
     */
    public void removeUnlistedWebSources(Set<String> listedPages, Set<String> listedDocuments) {
        if (listedPages == null || listedDocuments == null || listedPages.isEmpty()) {
            LOG.warn("A page or document list was not read - skipping removal of unlisted pages and documents");
            return;
        }
        List<String> removed = new ArrayList<>();
        for (String fileName : repository.findDistinctFileNames()) {
            if (fileName != null && fileName.contains(":http") && !fileName.startsWith(GLOSSARY_NAME + ":")
                    && !listedPages.contains(fileName) && !listedDocuments.contains(fileName)
                    && isLoadedByPipeline(fileName)) {
                removeSource(fileName, repository.findByFileName(fileName));
                removed.add(fileName);
            }
        }
        LOG.info("Removed {} pages/documents no longer listed: {}", removed.size(), removed);
    }

    /**
     * Embed the documents (PDF, Word, Markdown, text) in pipeline.documents-dir and remove
     * documents this pipeline loaded earlier whose file is gone. Documents are stored under
     * their file name, which the chatbot links as /docs/<name> (name.md links to name.pdf).
     */
    public void loadDocuments() {
        if (documentsDir.isBlank()) {
            LOG.info("pipeline.documents-dir is not set - documents skipped");
            return;
        }
        Path dir = Path.of(documentsDir);
        if (!Files.isDirectory(dir)) {
            LOG.error("Documents folder not found: {} - documents skipped", dir);
            return;
        }

        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing.filter(Files::isRegularFile)
                    .filter(f -> DOCUMENT_EXTENSIONS.contains(extension(f)))
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            LOG.error("Could not list documents folder: {} - documents skipped", dir, e);
            return;
        }

        // name.md is the text version of name.pdf - embed the .md only
        Set<String> markdownBases = files.stream().filter(f -> extension(f).equals("md"))
                .map(UrlController::baseName).collect(Collectors.toSet());
        files.removeIf(f -> extension(f).equals("pdf") && markdownBases.contains(baseName(f)));

        if (files.isEmpty()) {
            LOG.warn("No documents in {} - documents skipped (nothing removed)", dir);
            return;
        }
        LOG.info("Loading {} documents from {}", files.size(), dir);

        Set<String> present = new HashSet<>();
        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        for (Path file : files) {
            String fileName = file.getFileName().toString();
            present.add(fileName);
            try {
                String hash = documentHash(Files.readAllBytes(file));
                if (isStoredWithHash(fileName, hash)) {
                    unchanged.add(fileName);
                    continue;
                }
                List<Document> chunks = buildDocumentChunks(new FileSystemResource(file), fileName);
                if (chunks == null) {
                    failed.add(fileName);
                    continue;
                }
                switch (replaceSource(fileName, chunks, hash)) {
                    case ADDED -> added.add(fileName);
                    case UPDATED -> updated.add(fileName);
                    case UNCHANGED -> unchanged.add(fileName);
                }
            } catch (Exception e) {
                failed.add(fileName);
                LOG.error("Exception loading document: {} (existing entries kept)", fileName, e);
            }
        }

        // Documents uploaded through the Curation page have no content hash and are left alone
        List<String> removed = new ArrayList<>();
        for (String fileName : repository.findDistinctFileNames()) {
            if (fileName != null && !fileName.contains(":http") && !fileName.startsWith(TRIAL_FILE_PREFIX)
                    && !fileName.startsWith(TrialSummaryBuilder.FILE_NAME_PREFIX)
                    && !fileName.startsWith(TrialSummaryBuilder.OLD_FILE_NAME_PREFIX)
                    && !present.contains(fileName) && isLoadedByPipeline(fileName)) {
                removeSource(fileName, repository.findByFileName(fileName));
                removed.add(fileName);
            }
        }

        LOG.info("Documents complete. Files: {}, Added: {}, Updated: {}, Unchanged: {}, Failed: {}, Removed: {}",
                files.size(), added.size(), updated.size(), unchanged.size(), failed.size(), removed.size());
        LOG.info("Failed documents: {}", failed);
        LOG.info("Removed documents: {}", removed);
    }

    private List<Document> buildDocumentChunks(Resource source, String fileName) {
        try {
            List<Document> documents = new TikaDocumentReader(source).get().stream()
                    .map(doc -> {
                        Map<String, Object> metadata = new HashMap<>(doc.getMetadata());
                        metadata.put("filename", fileName);
                        return new Document(doc.getContent(), metadata);
                    })
                    .collect(Collectors.toList());

            // Scanned PDFs (page images, e.g. some redacted documents) have no text layer
            int textLength = documents.stream().mapToInt(doc -> doc.getContent().trim().length()).sum();
            if (textLength < MIN_DOCUMENT_TEXT) {
                LOG.warn("Document has almost no extractable text ({} chars) - probably a scanned PDF or a blank form, skipped{}: {}",
                        textLength, ocrAvailable ? "" : " (install Tesseract to read scanned PDFs)", fileName);
                return null;
            }

            // Same quality filter as uploads through the chat app
            List<Document> chunks = splitAndLabel(documents).stream()
                    .filter(chunk -> preprocessor.isQualityChunk(chunk.getContent()))
                    .collect(Collectors.toList());
            if (chunks.isEmpty()) {
                LOG.error("No usable text in document: {}", fileName);
                return null;
            }
            return chunks;
        } catch (Exception e) {
            LOG.error("Failed to read document: {}", fileName, e);
            return null;
        }
    }

    /**
     * Rows saved by this pipeline carry a content hash; manual uploads do not.
     */
    private boolean isLoadedByPipeline(String fileName) {
        return repository.findByFileName(fileName).stream().anyMatch(row -> row.getContentHash() != null);
    }

    private static String extension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase();
    }

    private static String baseName(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    /**
     * Fetch a page. Returns null if it could not be read or has almost no text.
     */
    private List<Document> fetchPage(String url) {
        List<Document> documents = new UrlDocumentReader(url).get();
        if (documents.isEmpty()) {
            LOG.error("Failed to fetch page: {} (existing entries kept)", url);
            return null;
        }
        int length = documents.stream().mapToInt(doc -> doc.getContent().trim().length()).sum();
        if (length < MIN_PAGE_TEXT) {
            LOG.warn("Page has almost no text ({} chars) - skipped (existing entries kept): {}", length, url);
            return null;
        }
        return documents;
    }

    /**
     * Source name of a page found by the crawl: its title without the site name or emoji.
     */
    private static String pageName(List<Document> content, String url) {
        Object title = content.get(0).getMetadata().get("title");
        String name = title == null ? "" : title.toString();
        name = name.replaceFirst("^\\s*SCGE Platform\\s*[\u2013\u2014|-]\\s*", "");
        if (name.isBlank() || name.trim().equals("SCGE Platform")) {
            // Platform pages without their own title: use the page heading (first line of text)
            name = content.get(0).getContent().trim().lines().findFirst().orElse("").replaceAll(":\\s*$", "");
        }
        name = name.codePoints()
                .filter(c -> c < 0x10000 && Character.getType(c) != Character.OTHER_SYMBOL && c != 0xFE0F)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().replaceAll("\\s+", " ").trim();
        if (name.length() > 200) {
            name = name.substring(0, 200).trim();
        }
        return name.isEmpty() || name.contains(":http") ? url : name;
    }

    private List<Document> chunksFor(List<Document> content, String fileName) {
        List<Document> documents = content.stream()
                .map(doc -> {
                    Map<String, Object> metadata = new HashMap<>(doc.getMetadata());
                    metadata.put("filename", fileName);
                    return new Document(doc.getContent(), metadata);
                })
                .collect(Collectors.toList());
        return splitAndLabel(documents);
    }

    private List<Document> splitAndLabel(List<Document> documents) {
        // STEP 1: Universal preprocessing for ANY document type
        List<Document> preprocessedDocs = preprocessor.preprocessDocuments(documents);
        LOG.debug("Preprocessed into {} clean documents", preprocessedDocs.size());

        if (preprocessedDocs.isEmpty()) {
            LOG.error("No usable content after preprocessing");
            throw new RuntimeException("Document preprocessing failed - no usable content found");
        }

        // STEP 2: Split into chunks with correct Spring AI settings
        TokenTextSplitter splitter = TokenTextSplitter.builder()
                .withChunkSize(800)                // Target chunk size in tokens
                .withMinChunkSizeChars(200)        // Minimum characters per chunk
                .withMinChunkLengthToEmbed(50)     // Minimum length to embed
                .withMaxNumChunks(10000)           // Maximum number of chunks
                .withKeepSeparator(true)           // Keep separators for readability
                .build();

        // STEP 3: Prefix every chunk with its source so later chunks still name the trial
        List<Document> chunks = ChunkLabeler.applyLabels(splitter.apply(ChunkLabeler.addLabels(preprocessedDocs)));
        LOG.debug("Split into {} chunks after preprocessing", chunks.size());
        return chunks;
    }

    /**
     * Store the chunks for one source. Nothing is embedded if the stored chunks have the same
     * content hash. New rows are saved before the old ones are deleted, so a failure keeps the
     * previous version instead of leaving the source missing. A dry run only counts and logs.
     */
    private LoadResult replaceSource(String fileName, List<Document> chunks) {
        return replaceSource(fileName, chunks, contentHash(chunks));
    }

    private LoadResult replaceSource(String fileName, List<Document> chunks, String hash) {
        List<DocumentEmbeddingOpenAI> existing = repository.findByFileName(fileName);

        if (!existing.isEmpty() && existing.stream().allMatch(e -> hash.equals(e.getContentHash()))) {
            LOG.info("Unchanged, not re-embedded: {}", fileName);
            return LoadResult.UNCHANGED;
        }

        LoadResult result = existing.isEmpty() ? LoadResult.ADDED : LoadResult.UPDATED;
        long tokens = chunks.stream().mapToLong(chunk -> tokenCounter.estimate(chunk.getContent())).sum();
        if (dryRun) {
            countEmbedded(chunks.size(), tokens);
            LOG.info("Would {} {} ({} chunks, about {} tokens)", result == LoadResult.ADDED ? "add" : "update",
                    fileName, chunks.size(), tokens);
            return result;
        }

        Set<Long> oldIds = existing.stream().map(DocumentEmbeddingOpenAI::getId).collect(Collectors.toSet());
        List<Document> hashedChunks = chunks.stream()
                .map(chunk -> {
                    Map<String, Object> metadata = new HashMap<>(chunk.getMetadata());
                    metadata.put("filename", fileName);
                    metadata.put("content_hash", hash);
                    return new Document(chunk.getContent(), metadata);
                })
                .collect(Collectors.toList());

        try {
            openaiVectorStore.add(hashedChunks);
        } catch (RuntimeException e) {
            // Remove any partially saved new rows; the previous version stays in place
            List<DocumentEmbeddingOpenAI> partial = repository.findByFileName(fileName).stream()
                    .filter(d -> !oldIds.contains(d.getId()))
                    .collect(Collectors.toList());
            repository.deleteAll(partial);
            throw e;
        }

        repository.deleteAll(existing);
        countEmbedded(hashedChunks.size(), tokens);
        LOG.info("{} {} ({} chunks)", existing.isEmpty() ? "Added" : "Updated", fileName, hashedChunks.size());
        return result;
    }

    /**
     * True if the source is stored and every row has this content hash.
     */
    private boolean isStoredWithHash(String fileName, String hash) {
        List<DocumentEmbeddingOpenAI> existing = repository.findByFileName(fileName);
        boolean stored = !existing.isEmpty() && existing.stream().allMatch(e -> hash.equals(e.getContentHash()));
        if (stored) {
            LOG.info("Unchanged file, not read again: {}", fileName);
        }
        return stored;
    }

    /**
     * Content hash of a document file: SHA-256 of the embedding model, the processing version,
     * whether OCR was available and the file bytes. Lets unchanged files be skipped before they
     * are read (reading scanned PDFs with OCR takes minutes).
     */
    private String documentHash(byte[] file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((embeddingModelName + "|" + embeddingDimensions + "|document-v" + DOCUMENT_PROCESSING_VERSION
                    + "|ocr=" + ocrAvailable + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(file);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * SHA-256 of the embedding model and the chunk texts, so a model change also forces re-embedding.
     */
    private String contentHash(List<Document> chunks) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((embeddingModelName + "|" + embeddingDimensions + "\n").getBytes(StandardCharsets.UTF_8));
            for (Document chunk : chunks) {
                digest.update(chunk.getContent().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Delete stored trials that are no longer Active (only Active trials are published).
     */
    private List<String> removeDeletedTrials(Set<String> trialIds) {
        List<String> removed = new ArrayList<>();
        if (trialIds.isEmpty()) {
            LOG.warn("No Active trials returned - skipping removal of trials that are no longer Active");
            return removed;
        }

        for (String fileName : repository.findDistinctFileNames()) {
            if (fileName == null || !fileName.startsWith(TRIAL_FILE_PREFIX)) {
                continue;
            }
            String nctId = fileName.substring(TRIAL_FILE_PREFIX.length()).trim();
            if (!trialIds.contains(nctId)) {
                List<DocumentEmbeddingOpenAI> rows = repository.findByFileName(fileName);
                removeSource(fileName, rows);
                removed.add(nctId);
                LOG.info("Trial no longer Active: {} ({} chunks)", nctId, rows.size());
            }
        }
        return removed;
    }

    /**
     * Load the trial summary documents and remove summary documents no longer generated.
     */
    private void loadTrialSummary(List<ClinicalTrialRecord> trials) {
        try {
            Map<String, String> summaries = TrialSummaryBuilder.build(trials);
            LOG.info("Built {} trial summary documents from {} trials", summaries.size(), trials.size());

            int changed = 0;
            for (Map.Entry<String, String> summary : summaries.entrySet()) {
                Map<String, Object> metadata = new HashMap<>();
                metadata.put("filename", summary.getKey());
                List<Document> chunks = splitAndLabel(List.of(new Document(summary.getValue(), metadata)));
                if (replaceSource(summary.getKey(), chunks) != LoadResult.UNCHANGED) {
                    changed++;
                }
            }

            int removed = 0;
            for (String fileName : repository.findDistinctFileNames()) {
                boolean isSummary = fileName != null
                        && (fileName.startsWith(TrialSummaryBuilder.FILE_NAME_PREFIX)
                            || fileName.startsWith(TrialSummaryBuilder.OLD_FILE_NAME_PREFIX));
                if (isSummary && !summaries.containsKey(fileName)) {
                    removeSource(fileName, repository.findByFileName(fileName));
                    removed++;
                }
            }
            LOG.info("Trial summary: {} documents added or updated, {} unchanged, {} removed",
                    changed, summaries.size() - changed, removed);

        } catch (Exception e) {
            // Trial pages are already loaded; a summary failure should not fail the run
            LOG.error("Failed to load trial summary documents", e);
        }
    }

}
