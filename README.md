# cellosaurus-pipeline

Imports cell lines from the Cellosaurus database (Expasy) into RGD.

## Modules

### Cell Line Loader (default)

Downloads the Cellosaurus OBO file and syncs cell line records with RGD.

1. **Parse** — reads cellosaurus.obo, extracting cell line symbols, names, species, synonyms,
   cross-references (NCI, ORDO, ATCC, etc.), and hierarchical relationships
2. **QC cell lines** — compares incoming records against RGD; inserts new, updates changed,
   withdraws obsolete cell lines (cell-line rows are never physically deleted, only marked
   `WITHDRAWN`)
3. **Sync aliases** — loads new cell line aliases (synonyms); aliases are never deleted by policy
4. **Sync associations** — maintains both cell-line-to-gene associations (parsed from
   HGNC / UniProtKB / MGI / VGNC / RGD references in the OBO) and cell-line-to-cell-line
   parent-child relationships
5. **Sync XDB IDs** — loads/updates/deletes external database cross-references
6. **NCI xrefs in RDO** — NCIt ids from Cellosaurus are assigned to RDO terms:
   - an RDO term may have multiple NCI xrefs, from different sources
   - every NCIt id goes to its single best matching RDO term, by NCIt term name (term names first,
     then exact synonyms; a species prefix like 'Mouse ' is ignored); NCIt ids matching no term,
     or several terms equally, are skipped (ambiguous ones are logged)
   - a new NCI xref is inserted with source CELLOSAURUS, unless its NCIt id is already in RDO, from any source
   - CELLOSAURUS NCI xrefs with the same NCIt id and term as incoming data are kept; the others are obsolete
     and deleted when there is evidence they are wrong: the NCIt id is no longer in Cellosaurus, is in RDO
     from another source, now matches another term best, or now matches several terms equally
   - CELLOSAURUS NCI xrefs whose NCIt term name matches no RDO term (f.e. after a term rename) are kept
   - deletes are skipped when their count exceeds `nciXrefsDeleteThreshold` (AppConfigure.xml, default 5%)
   - an NCIt id whose best matching term changed moves to the new term in one run
   - all inserts, deletes and ambiguous matches are logged in `logs/nci_xrefs.log`

`dryRun` in AppConfigure.xml runs everything without changing the database; detail logs are prefixed with `[DRY RUN]`.

### Disease Annotator (`--annotator`)

Creates disease (RDO) annotations for cell lines based on NCI and ORDO cross-references.

1. Maps NCI and ORDO accessions from cell line XDB IDs to RDO terms via ontology synonyms
2. Inserts new annotations, updates existing ones, deletes stale annotations
   (subject to a configurable deletion threshold)

## Notes

- If a cell line has one species, that species is used. If multiple or none, species is set to 'All'.

## Build and run

Requires Java 17. Built with Gradle:
```
./gradlew clean assembleDist
```