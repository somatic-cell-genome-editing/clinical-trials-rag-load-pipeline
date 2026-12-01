# clinical-trials-rag-load-pipeline
A pipeline to load or update clinical trials for rag database

## Dry run

`./run.sh --dry-run` (or `pipeline.dry-run=true` in application.properties) reads the trials,
pages and documents and logs what would be added, updated and removed, with the estimated
OpenAI embedding cost. It makes no OpenAI calls and does not change the database.
The cost estimate uses `pipeline.embedding-price-per-million-tokens` (default 0.13, the
text-embedding-3-large price).

## What is embedded

- Active clinical trials, trial summaries and the glossary (definitions table), from the SCGE
  Platform database.
- The public part of the SCGE Platform, crawled from its home page and the `{platform}` pages in
  `site-pages.txt`: CTD section pages, IND overview, resources and templates pages, and the linked
  IND templates, forms and regulatory documents. Only paths that need no login are followed
  (`/home`, `/privacy`, `/data/**`, `/public/**`, `/forms_public/**`); trial search and trial
  report pages are skipped because trials are loaded from the database.
- Public pages: `site-pages.txt` plus every page and post in the WordPress site map
  (`pipeline.sitemap-url`, default https://scge.mcw.edu/wp-sitemap.xml, read on every run).
  Exclude a page with a `! URL` line in `site-pages.txt`.
- Public documents: `site-documents.txt` plus the documents linked from the public regulatory
  documents page and the files in `/assistant/docs` (listed by the chat app's `/document-list`).
- Scanned PDFs are read with OCR when Tesseract is installed (`dnf install tesseract` on Rocky
  Linux); otherwise they are skipped. Unchanged files are not read again.
