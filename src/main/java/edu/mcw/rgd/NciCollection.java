package edu.mcw.rgd;

import edu.mcw.rgd.datamodel.SpeciesType;
import edu.mcw.rgd.datamodel.ontologyx.Term;
import edu.mcw.rgd.datamodel.ontologyx.TermSynonym;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;

/**
 * collection of all NCIt ids mapped to actual term names;
 * assign NCI:Cxxx ids to RDO: terms as xrefs:
 * <ol>
 * <li>an RDO term may have multiple NCI xrefs, from different sources</li>
 * <li>every incoming NCI id is assigned to its single best matching RDO term;
 *     NCI ids matching no term, or several terms equally, are skipped</li>
 * <li>an incoming NCI xref is inserted with source CELLOSAURUS, unless its NCI id is already in RDO, from any source;
 *     CELLOSAURUS xrefs about to be deleted do not count, so an NCI id moves to its new best term in one run</li>
 * <li>CELLOSAURUS NCI xrefs with the same NCI id and term as incoming are matched and kept</li>
 * <li>CELLOSAURUS NCI xrefs that are not matched are obsolete and deleted at the end, when there is evidence they are wrong:
 *     their NCI id is no longer in Cellosaurus, is in RDO from another source, now matches another term best,
 *     or now matches several terms equally; xrefs whose NCI term name matches no RDO term (f.e. after a term rename)
 *     are kept; deletes are skipped if their count exceeds the delete threshold</li>
 * </ol>
 */
public class NciCollection {

    static final String SOURCE = "CELLOSAURUS";

    private final Logger log = LogManager.getLogger("status");
    private final Logger logNciXrefs = LogManager.getLogger("nci_xrefs");
    private final Logger logWarnings = LogManager.getLogger("warnings");

    // THREAD SAFE SINGLETON -- start
    // private instance, so that it can be accessed by only by getInstance() method
    private static NciCollection instance;

    private NciCollection() {
        // private constructor
    }

    //synchronized method to control simultaneous access
    synchronized public static NciCollection getInstance() {
        if (instance == null) {
            // if instance is null, initialize
            instance = new NciCollection();
        }
        return instance;
    }
    // THREAD SAFE SINGLETON -- end


    // incoming NCI ids mapped to NCIt term names
    private final Map<String,String> incoming = new HashMap<>();

    // normalized RDO term names and exact synonyms, mapped to term accs
    private Map<String, Set<String>> termNameMap;
    private Map<String, Set<String>> synonymMap;
    private List<String> speciesPrefixes;

    record ObsoleteXref(TermSynonym xref, String reason) {}

    public void addIncoming(String accession, String termName) {

        // there is only one instance of this class
        synchronized (incoming) {
            incoming.put(accession, termName);
        }
    }

    /**
     * sync NCI xrefs in RDO with incoming data
     * @param deleteThreshold max percentage of CELLOSAURUS NCI xrefs that can be deleted, f.e. '5%'
     */
    synchronized public void qc(Dao dao, CounterPool counters, String deleteThreshold) throws Exception {

        termNameMap = buildNormalizedTermNamesForRDO(dao);
        synonymMap = buildNormalizedSynonymsForRDO(dao);
        speciesPrefixes = buildSpeciesPrefixes();

        counters.add("NCI_IDS_INCOMING", incoming.size());

        // RULE 2: every incoming NCI id is assigned to its single best matching RDO term
        Map<String, String> bestTerms = new TreeMap<>(); // NCI id -> term acc
        for( Map.Entry<String,String> entry: new TreeMap<>(incoming).entrySet() ) {
            String nciId = entry.getKey();
            Set<String> termAccs = getMatchingTerms(entry.getValue());
            if( termAccs.isEmpty() ) {
                counters.increment("NCI_IDS_NO_RDO_MATCH");
            } else if( termAccs.size()>1 ) {
                counters.increment("NCI_IDS_AMBIGUOUS_RDO_MATCH");
                logNciXrefs.debug("AMBIGUOUS "+nciId+" ["+entry.getValue()+"] matches "+termAccs);
            } else {
                bestTerms.put(nciId, termAccs.iterator().next());
            }
        }

        // NCI xrefs in RDO: NCI ids from other sources, and CELLOSAURUS xrefs
        Set<String> nciIdsFromOtherSources = new HashSet<>();
        List<TermSynonym> cellosaurusXrefs = new ArrayList<>();
        for( TermSynonym ts: dao.getRdoNciXrefs() ) {
            if( SOURCE.equals(ts.getSource()) ) {
                cellosaurusXrefs.add(ts);
            } else {
                nciIdsFromOtherSources.add(ts.getName());
            }
        }

        // RULE 4: CELLOSAURUS xrefs with the same NCI id and term as incoming are matched; the rest are obsolete
        Set<String> nciIdsStayingInRdo = new HashSet<>(nciIdsFromOtherSources);
        List<ObsoleteXref> obsoleteXrefs = new ArrayList<>();
        for( TermSynonym ts: cellosaurusXrefs ) {
            String reason = getObsoleteReason(ts, bestTerms, nciIdsFromOtherSources);
            if( reason==null ) {
                counters.increment(bestTerms.containsKey(ts.getName()) ? "NCI_XREFS_MATCHED" : "NCI_XREFS_KEPT_NO_RDO_MATCH");
                nciIdsStayingInRdo.add(ts.getName());
            } else {
                obsoleteXrefs.add(new ObsoleteXref(ts, reason));
            }
        }

        // safeguard: obsolete xrefs are not deleted if there are too many of them
        int deleteLimit = parseThreshold(deleteThreshold) * cellosaurusXrefs.size() / 100;
        boolean deleteAllowed = obsoleteXrefs.size() <= deleteLimit;
        if( !deleteAllowed ) {
            // obsolete xrefs stay in RDO, so their NCI ids cannot be inserted elsewhere
            for( ObsoleteXref o: obsoleteXrefs ) {
                nciIdsStayingInRdo.add(o.xref().getName());
            }
        }

        // RULE 3: incoming NCI xrefs are inserted, unless their NCI id stays in RDO, from any source
        for( Map.Entry<String,String> entry: bestTerms.entrySet() ) {
            String nciId = entry.getKey();
            String termAcc = entry.getValue();

            if( nciIdsFromOtherSources.contains(nciId) ) {
                counters.increment("NCI_IDS_IN_RDO_FROM_OTHER_SOURCES");
                continue;
            }
            if( nciIdsStayingInRdo.contains(nciId) ) {
                continue; // matched CELLOSAURUS xref, or obsolete xref that is not deleted
            }

            TermSynonym tsyn = new TermSynonym();
            tsyn.setSource(SOURCE);
            tsyn.setType("xref");
            tsyn.setTermAcc(termAcc);
            tsyn.setName(nciId);
            tsyn.setCreatedDate(new Date());
            tsyn.setLastModifiedDate(new Date());
            dao.insertTermSynonym(tsyn, "["+incoming.get(nciId)+"]");
            counters.increment("NCI_XREFS_INSERTED");
        }

        // RULE 5: delete obsolete CELLOSAURUS NCI xrefs
        if( obsoleteXrefs.isEmpty() ) {
            return;
        }
        if( deleteAllowed ) {
            for( ObsoleteXref o: obsoleteXrefs ) {
                dao.deleteTermSynonym(o.xref(), o.reason());
            }
            counters.add("NCI_XREFS_DELETED_OBSOLETE", obsoleteXrefs.size());
        } else {
            log.warn("*** NCI XREFS DELETE ABORTED: count of obsolete CELLOSAURUS NCI xrefs "+obsoleteXrefs.size()
                    +" exceeds the "+deleteThreshold+" limit of "+deleteLimit+"; see logs/nci_xrefs.log");
            for( ObsoleteXref o: obsoleteXrefs ) {
                logNciXrefs.debug("NOT DELETED (limit exceeded) "+o.xref().getName()+" "+o.xref().getTermAcc()+" "+o.reason());
            }
            counters.add("NCI_XREFS_OBSOLETE_NOT_DELETED", obsoleteXrefs.size());
        }
    }

    /**
     * a CELLOSAURUS NCI xref is obsolete when incoming data does not assign its NCI id to its term
     * @return reason why the xref is obsolete, or null if it is not obsolete
     */
    String getObsoleteReason(TermSynonym ts, Map<String,String> bestTerms, Set<String> nciIdsFromOtherSources) {

        String nciId = ts.getName();
        String nciTermName = incoming.get(nciId);
        if( nciTermName==null ) {
            return "[NCI id no longer in Cellosaurus]";
        }
        if( nciIdsFromOtherSources.contains(nciId) ) {
            return "[NCI id is in RDO from another source]";
        }
        String bestTerm = bestTerms.get(nciId);
        if( bestTerm==null ) {
            Set<String> termAccs = getMatchingTerms(nciTermName);
            // NCI term name matching no RDO term (f.e. after a term rename) is no evidence the xref is wrong: keep it
            return termAccs.isEmpty()
                    ? null
                    : "[NCI term name matches several RDO terms "+termAccs+": "+nciTermName+"]";
        }
        if( !bestTerm.equals(ts.getTermAcc()) ) {
            return "[NCI id moved to best matching term "+bestTerm+": "+nciTermName+"]";
        }
        return null;
    }

    // '5%' -> 5
    static int parseThreshold(String threshold) {
        String s = threshold==null ? "" : threshold.trim();
        if( !s.endsWith("%") ) {
            throw new IllegalArgumentException("delete threshold must be a percentage, f.e. '5%': ["+threshold+"]");
        }
        return Integer.parseInt(s.substring(0, s.length()-1).trim());
    }

    /**
     * RDO terms matching the NCI term name, by term name first, then by exact synonym
     * @return sorted set of term accs, possibly empty
     */
    Set<String> getMatchingTerms(String nciTermName) {

        // remove from term name the possible species prefix
        String termName2 = nciTermName;
        for( String speciesPrefix: speciesPrefixes ) {
            if( nciTermName.startsWith(speciesPrefix) ) {
                termName2 = nciTermName.substring(speciesPrefix.length());
                break;
            }
        }
        String normalizedTermName = normalizeName(termName2);

        Set<String> termAccs = termNameMap.get(normalizedTermName);
        if( termAccs==null ) {
            termAccs = synonymMap.get(normalizedTermName);
        }
        return termAccs==null ? Collections.emptySet() : termAccs;
    }

    // build list of term name prefixes, f.e. 'Rat ' etc based on the current species list
    List<String> buildSpeciesPrefixes() {
        List<String> prefixes = new ArrayList<>();
        for( int sp: SpeciesType.getSpeciesTypeKeys() ) {
            if( !SpeciesType.isSearchable(sp) ) {
                continue;
            }
            String speciesName = SpeciesType.getCommonName(sp);
            // capitalize first char and add a trailing space
            String speciesPrefix = speciesName.substring(0, 1).toUpperCase() + speciesName.substring(1) + " ";
            prefixes.add(speciesPrefix);
        }
        prefixes.add("Canine "); // for dog
        prefixes.add("Porcine "); // for pig
        return prefixes;
    }

    Map<String, Set<String>> buildNormalizedTermNamesForRDO(Dao dao) throws Exception {

        Map<String, Set<String>> result = new HashMap<>();
        List<Term> terms = dao.getActiveTerms("RDO");
        for( Term t: terms ) {
            addNormalizedName(result, t.getTerm(), t.getAccId(), "name conflict");
        }
        return result;
    }

    Map<String, Set<String>> buildNormalizedSynonymsForRDO(Dao dao) throws Exception {

        Map<String, Set<String>> result = new HashMap<>();
        List<TermSynonym> synonyms = dao.getActiveSynonymsByType("RDO", "exact_synonym");
        for( TermSynonym ts: synonyms ) {
            addNormalizedName(result, ts.getName(), ts.getTermAcc(), "synonym conflict");
        }
        return result;
    }

    void addNormalizedName(Map<String, Set<String>> map, String name, String termAcc, String conflictMsg) {
        String normalizedName = normalizeName(name);
        if( normalizedName.isEmpty() ) {
            return;
        }
        Set<String> termAccs = map.computeIfAbsent(normalizedName, k -> new TreeSet<>());
        if( termAccs.add(termAcc) && termAccs.size()>1 ) {
            logWarnings.debug(conflictMsg+": "+name+" "+termAccs);
        }
    }

    String normalizeName(String synonym) {
        if( synonym==null || synonym.length()<=3 )
            return "";
        String processedName = synonym.toLowerCase();

        String[] words = processedName.replace('-',' ').replace(',',' ').replace('(',' ').replace(')',' ').replace('/',' ')
                .split("[\\s]");
        Arrays.sort(words);
        return Utils.concatenate(words, ".");
    }
}
