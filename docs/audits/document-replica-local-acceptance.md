# Private document reconstruction acceptance

The public repository contains only code and synthetic tests. Owner files, OCR and exported workbooks must stay on the owner-controlled machine; do not attach them to public issues or CI artifacts.

Use the portable JVM bundle from the document-sample CI job. Convert scanned PDF pages and unsupported image formats locally to PNG. Produce standard OCR TSV with a local reader; then run DocumentReplicaCliKt with input PNG, TSV, and output XLSX. The CLI calls the same SpatialDocument and OoxmlSpreadsheetWriter as the application. Its external OCR adapter is not a test of the production AI provider or PDF routing.

Check separately: observed ruling topology against visually counted cells; OCR transcription against source; word/token preservation from OCR to layout; native merges and borders; no overlapping merge ranges; source image byte equality; Office render and print comparison. A high score in one check cannot substitute for another. Originals, including handwritten signatures/seals, remain on a separate clearly labelled reference sheet; edited text is not authenticated by that reference.

Recovery is heuristic. Small genuine horizontal sub-grid boundaries inside a wide grid can still be missed; never certify exact reconstruction from a cell count alone.
