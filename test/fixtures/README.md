# Data of the tests

| file | what it is |
|---|---|
| `catalog-v3.json` | the catalog that lumen-os makes from its recorded releases, unsigned, serial 100. `COPIES.tsv` has the command that makes it anew. After that the test "catalog: what the published builds give each model" names what has changed |
| `z9x-1.0.9-SHA256SUMS`, `z9x-hb-1.0.9-SHA256SUMS` and their `.sig` | the signed lists of two published releases of Lumen OS 1.0.9 |
| `stock/<model>.txt` | a few properties of the system of five models: what identifies the build and its partitions. Nothing of a certain projector is in them. The test "dump on five stock models" gives them to the made-up projector |
