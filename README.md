# clinical-trials-rag-load-pipeline
A pipeline to load or update clinical trials for rag database

## Dry run

`./run.sh --dry-run` (or `pipeline.dry-run=true` in application.properties) reads the trials,
pages and documents and logs what would be added, updated and removed, with the estimated
OpenAI embedding cost. It makes no OpenAI calls and does not change the database.
The cost estimate uses `pipeline.embedding-price-per-million-tokens` (default 0.13, the
text-embedding-3-large price).
