package edu.mcw.scge;

import edu.mcw.scge.controller.UrlController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;
import java.util.Set;

@SpringBootApplication
public class ClinicalTrialsUpdatePipeline implements CommandLineRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ClinicalTrialsUpdatePipeline.class);

    @Autowired
    private UrlController urlController;

    public static void main(String[] args) {
        LOG.info("=== Clinical Trials Update Pipeline Starting ===");
        SpringApplication app = new SpringApplication(ClinicalTrialsUpdatePipeline.class);
        app.setWebApplicationType(WebApplicationType.NONE);  // NOT a web application!
        System.exit(SpringApplication.exit(app.run(args)));
    }

    @Override
    public void run(String... args) throws Exception {
        try {
            // ./run.sh --dry-run (or pipeline.dry-run=true) reports what would change without
            // calling OpenAI or changing the database
            if (Arrays.asList(args).contains("--dry-run")) {
                urlController.setDryRun(true);
            }
            LOG.info("Starting clinical trials update process...{}",
                    urlController.isDryRun() ? " (DRY RUN - no OpenAI calls, no database changes)" : "");
            long startTime = System.currentTimeMillis();

            // Clinical trials, then public SCGE pages and documents; each part logs its own failures
            urlController.loadClinicalTrials();
            urlController.loadGlossary();
            Set<String> pages = urlController.loadSitePages();
            Set<String> documents = urlController.loadWebDocuments();
            urlController.removeUnlistedWebSources(pages, documents);
            urlController.loadDocuments();
            urlController.logTotals();

            long endTime = System.currentTimeMillis();
            long elapsedSeconds = (endTime - startTime) / 1000;
            long minutes = elapsedSeconds / 60;
            long seconds = elapsedSeconds % 60;

            LOG.info("=== Clinical Trials Update Pipeline Complete ===");
            LOG.info("Total execution time: {}m {}s", minutes, seconds);

        } catch (Exception e) {
            LOG.error("=== Clinical Trials Update Pipeline FAILED ===", e);
            throw e; // Re-throw to set proper exit code
        }
    }
}
