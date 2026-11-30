package org.intermine.bio.dataconversion;

import java.io.Reader;
import java.text.ParseException;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.intermine.dataconversion.ItemWriter;
import org.intermine.metadata.Model;
import org.intermine.xml.full.Item;

import com.opencsv.CSVParser;
import com.opencsv.CSVParserBuilder;
import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import com.opencsv.exceptions.CsvMalformedLineException;

/*
 * Copyright (C) 2024-2025 MDRMine
 * Modified from 2002-2019 FlyMine
 *
 * This code may be freely distributed and modified under the
 * terms of the GNU Lesser General Public Licence.  This should
 * be distributed with the code.  See the LICENSE file for more
 * information or http://www.gnu.org/copyleft/lesser.html.
 *
 */

/**
 * 
 * @author
 */
public class BiolinccConverter extends CacheConverter {
    //
    private static final String DATASET_TITLE = "BioLINCC study search 20261118";
    private static final String DATA_SOURCE_NAME = "BioLINCC";
    private static final String DATA_SOURCE_DESC = "Biologic Specimen and Data Repository Information Coordinating Center (NIH)";

    private static final Pattern P_HEADER = Pattern.compile("\\w+.*");
    private static final Pattern P_STUDY_YEARS = Pattern.compile("^([\\d+]{4}|Ongoing).*([\\d+]{4}|Ongoing).*$");

    private static final String AGE_ADULT = "Adult";
    private static final String AGE_PEDIATRIC = "Pediatric";
    private static final String AGE_ALL = "Both";
    private static final String STUDY_YEAR_ONGOING = "Ongoing";
    private static final String STUDY_TYPE_CLINICAL_TRIAL = "Clinical Trial";
    private static final String STUDY_TYPE_EPIDEMIOLOGY_STUDY = "Epidemiology Study";
    private static final String STUDY_TYPE_MIXED = "Clinical Trial/Epidemiology Study";
    private static final String STUDY_TYPE_PROGRAM_EVALUATION = "Program Evaluation";

    private Set<String> seenNctIds = new HashSet<String>();
    private Map<String, Integer> fieldsToInd;

    /**
     * Constructor
     * 
     * @param writer the ItemWriter used to handle the resultant items
     * @param model  the Model
     */
    public BiolinccConverter(ItemWriter writer, Model model) {
        super(writer, model, DATA_SOURCE_NAME, DATASET_TITLE);
    }

    /**
     * TODO
     * 
     * @param reader
     * @throws Exception
     */
    public void parseData(Reader reader) throws Exception {
        final CSVParser parser = new CSVParserBuilder()
                .withSeparator(',')
                // TODO check if withquotechar working, otherwise needs removeQuotes
                .withQuoteChar('"')
                .build();
        final CSVReader csvReader = new CSVReaderBuilder(reader)
                .withCSVParser(parser)
                .build();

        /* Headers */
        this.fieldsToInd = this.getHeaders(csvReader.readNext());

        /* Reading file */
        boolean skipNext = false;

        // nextLine[] is an array of values from the line
        String[] nextLine = csvReader.readNext();

        // TODO: performance tests? compared to iterator
        while (nextLine != null) {
            if (!skipNext) {
                this.parseAndStoreTrial(nextLine);
            } else {
                skipNext = false;
            }

            try {
                nextLine = csvReader.readNext();
            } catch (CsvMalformedLineException e) {
                this.writeLog("Failed to parse line");
                nextLine = new String[0];
                skipNext = true;
            }
        }

        csvReader.close();
    }

    public void parseAndStoreTrial(String[] lineValues) throws Exception {
        String biolinccID = this.getAndCleanValue(lineValues, "Accession Number");
        String clinicalTrialUrls = this.getAndCleanValue(lineValues, "Clinical trial urls");

        Set<String> nctIds = this.getNctIdsFromUrls(clinicalTrialUrls);
        IDsHandler idsH = this.parseTrialIDs(biolinccID, nctIds);
        Item study = this.getOrCreateStudyWithIDs(idsH);

        /* Study title */
        String studyName = this.getAndCleanValue(lineValues, "Study Name");

        if (study == null) {
            this.writeLog("Skipping study with no unique ID, title: " + studyName);
            return;
        }

        this.currentTrialID = ConverterUtils.getAttrValue(study, "primaryIdentifier");

        // TODO: construct URLs and do something with them
        List<String> ctgUrls = null;

        // Study acronym
        String acronym = this.getAndCleanValue(lineValues, "Acronym");
        this.parseStudyTitle(study, studyName, acronym);

        // Unused, not in our model? (says if biolincc study or not)
        String collectionType = this.getAndCleanValue(lineValues, "Collection Type");

        String background = this.getAndCleanValue(lineValues, "Background");
        String objectives = this.getAndCleanValue(lineValues, "Objectives");
        // TODO: other fields to construct description?
        this.constructDescription(study, background, objectives);

        /* BioLINCC registry entry */
        String biolinccUrl = this.getAndCleanValue(lineValues, "BioLINCC URL");

        // Unused, not in our model
        String covidStudyClassification = this.getAndCleanValue(lineValues, "COVID study classification");

        /* Study age IC */
        String cohortType = this.getAndCleanValue(lineValues, "Cohort type");
        this.parseAge(study, cohortType);

        /* Study primary outcome(s) */
        String conclusions = this.getAndCleanValue(lineValues, "Conclusions");
        this.parseConclusions(study, conclusions);

        /* Study conditions */
        String conditions = this.getAndCleanValue(lineValues, "Conditions");
        this.parseConditions(study, conditions);

        // TODO: unused free text
        String design = this.getAndCleanValue(lineValues, "Design");

        // Unused, "Has Specimens" and "Has Study Datasets" have the same information
        String availableResources = this.getAndCleanValue(lineValues, "Available resources");
        // Unused, unsure what this indicates
        String isPublicUseDataset = this.getAndCleanValue(lineValues, "Is public use dataset");

        // Used for both clinical datasets and specimens datasets
        String specificConsentRestrictions = this.getAndCleanValue(lineValues, "Specific Consent Restrictions");

        /* StudyObject + IPDDataset for clinical data */
        String commercialUseDataRestrictions = this.getAndCleanValue(lineValues,
                "Commercial use data restrictions");
        String dataRestrictionsBasedOnAreaOfResearch = this.getAndCleanValue(lineValues,
                "Data restrictions based on area of research");
        String irbApprovalRequiredForData = this.getAndCleanValue(lineValues, "IRB approval required for data");
        String studyOpenDateData = this.getAndCleanValue(lineValues, "Study Open Date (Data)");
        String hasStudyDatasets = this.getAndCleanValue(lineValues, "Has Study Datasets");
        try {
            if (ConverterUtils.booleanFromString(hasStudyDatasets)) {
                this.parseClinicalDatasets(study, specificConsentRestrictions, commercialUseDataRestrictions,
                        dataRestrictionsBasedOnAreaOfResearch,
                        irbApprovalRequiredForData, studyOpenDateData);
            }
        } catch (ParseException e) {
            this.writeLog("Error: unexpected value in 'Has Study Datasets': " + hasStudyDatasets);
        }

        /* StudyObject + IPDDataset for biospecimens */
        String commercialUseSpecimenRestrictions = this.getAndCleanValue(lineValues,
                "Commercial use specimen restrictions");
        String nonGeneticUseSpecimenRestrictions = this.getAndCleanValue(lineValues,
                "Non-genetic use specimen restrictions based on area of use");
        String geneticUseAreaOfResearchRestrictions = this.getAndCleanValue(lineValues,
                "Genetic use area of research restrictions");
        String geneticUseOfSpecimensAllowed = this.getAndCleanValue(lineValues,
                "Genetic use of specimens allowed?");
        String materialTypes = this.getAndCleanValue(lineValues, "Material Types");
        String studyOpenDateSpecimens = this.getAndCleanValue(lineValues, "Study Open Date (Specimens)");
        String hasSpecimens = this.getAndCleanValue(lineValues, "Has Specimens");
        try {
            if (ConverterUtils.booleanFromString(hasSpecimens)) {
                this.parseBiospecimen(study, specificConsentRestrictions, commercialUseSpecimenRestrictions,
                        nonGeneticUseSpecimenRestrictions, geneticUseAreaOfResearchRestrictions,
                        geneticUseOfSpecimensAllowed, materialTypes, studyOpenDateSpecimens);
            }
        } catch (ParseException e) {
            this.writeLog("Error: unexpected value in 'Has Specimens': " + hasSpecimens);
        }

        // Unused
        String extraStudyDetails = this.getAndCleanValue(lineValues, "Extra Study Details");

        // TODO: StudyCondition?
        String hivStudyClassification = this.getAndCleanValue(lineValues, "HIV study classification");

        // ? Unused
        // String ingestionStatus = this.getAndCleanValue(lineValues, "Ingestion
        // Status");

        // TODO: create Organisation item?
        String nhlbiDivision = this.getAndCleanValue(lineValues, "NHLBI Division");

        /* Organisation: clinical trial network/research program */
        String network = this.getAndCleanValue(lineValues, "Network");
        this.parseNetwork(study, network);

        /* Person: scientific contact */
        String parentStudyContactEmail = this.getAndCleanValue(lineValues, "Parent Study Contact Email");
        String parentStudyContactName = this.getAndCleanValue(lineValues, "Parent Study Contact Name");
        this.parseStudyContact(study, parentStudyContactEmail, parentStudyContactName);

        /* Study IEC */
        // TODO: also contains number of participants
        String participants = this.getAndCleanValue(lineValues, "Participants");
        this.parseIEC(study, participants);

        String publicationUrls = this.getAndCleanValue(lineValues, "Publication urls");
        String publications = this.getAndCleanValue(lineValues, "Publications");
        this.parsePublications(study, publicationUrls, publications);

        // TODO: use for Relationship items (for now not really possible)
        String relatedStudies = this.getAndCleanValue(lineValues, "Related studies");

        /* Study website SO */
        String studyWebsite = this.getAndCleanValue(lineValues, "Study Website");

        /* Study start and end dates */
        String studyYears = this.getAndCleanValue(lineValues, "Study Years");
        String studyPeriod = this.getAndCleanValue(lineValues, "Study period");
        this.parseStudyYears(study, studyYears, studyPeriod);

        String studyType = this.getAndCleanValue(lineValues, "Study type");
        this.parseStudyType(study, studyType);

        this.currentTrialID = null;
    }

    public IDsHandler parseTrialIDs(String accessionNumber, Set<String> nctIds) {
        IDsHandler idsH = null;

        // From the current MDR documentation: "BioLINCC Ids (e.g. HLB01461719a,
        // HLB00510606a) have been found to change over time [...]. They can therefore
        // not be used as an identifier"
        ID biolinccID = new ID(accessionNumber, ConverterCVT.ID_SOURCE_NHLBI, ConverterCVT.ID_TYPE_BIOLINCC, false);

        idsH = new IDsHandler(this.dataSourceName, nctIds);
        idsH.addId(biolinccID);

        if (!ConverterUtils.isBlankOrNull(accessionNumber)) {
            this.currentTrialID = accessionNumber;
        } else {
            ID uid = idsH.getAnyUid();
            if (uid != null) {
                this.currentTrialID = uid.getId();
            }
        }

        idsH.addId(biolinccID);

        return idsH;
    }

    /**
     * TODO
     * 
     * @param clinicalTrialUrls
     * @return
     */
    public Set<String> getNctIdsFromUrls(String clinicalTrialUrls) {
        Set<String> parsedIds = new HashSet<String>();

        if (!ConverterUtils.isBlankOrNull(clinicalTrialUrls)) {
            String[] urls = clinicalTrialUrls.split(", ");
            Matcher mUrl;

            for (String url : urls) {
                mUrl = ConverterUtils.P_ID_AT_END_OF_URL.matcher(url);
                if (mUrl.matches()) {
                    parsedIds.add(mUrl.group(1));
                } else {
                    this.writeLog("Failed to match CTG URL: " + url);
                }
            }
        }

        return parsedIds;
    }

    /**
     * TODO
     * Same as CTG
     * 
     * @param study
     * @param studyTitle
     */
    public void parseStudyTitle(Item study, String studyTitle, String acronym) throws Exception {
        boolean titleSet = false;

        /* Public title */
        if (ConverterUtils.isValidValue(studyTitle)) {
            study.setAttributeIfNotNull("title", studyTitle);
            titleSet = true;
        }

        /* Acronym */
        if (ConverterUtils.isValidValue(acronym)) {
            if (!titleSet) {
                study.setAttributeIfNotNull("title", acronym);
            }

            study.setAttributeIfNotNull("acronym", acronym);
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param background
     * @param objectives
     */
    public void constructDescription(Item study, String background, String objectives) {
        StringBuilder sb = new StringBuilder();

        // Background
        if (ConverterUtils.isValidValue(background)) {
            sb.append("Background: ");
            sb.append(background);
        }

        // Objectives
        if (ConverterUtils.isValidValue(objectives)) {
            if (!sb.toString().isEmpty()) {
                if (!sb.toString().endsWith(".")) {
                    sb.append(".");
                }
                sb.append(" ");
            }
            sb.append("Objectives: ");
            sb.append(background);
        }

        study.setAttributeIfNotNull("description", sb.toString());
    }

    /**
     * TODO
     * 
     * @param study
     * @param cohortType
     */
    public void parseAge(Item study, String cohortType) {
        if (!ConverterUtils.isBlankOrNull(cohortType)) {
            String minAge = null;
            String maxAge = null;
            String ageGroup = null;

            if (cohortType.equalsIgnoreCase(BiolinccConverter.AGE_ADULT)) {
                minAge = "18";
                maxAge = ConverterCVT.AGE_MAX_YEARS;

                // Assuming here that adult includes older adults as well
                ageGroup = ConverterUtils
                        .getAgeGroupStr(EnumSet.of(ConverterCVT.AgeGroup.Adult, ConverterCVT.AgeGroup.OlderAdult));
            } else if (cohortType.equalsIgnoreCase(BiolinccConverter.AGE_PEDIATRIC)) {
                minAge = ConverterCVT.AGE_MIN_YEARS;
                maxAge = "17";
                ageGroup = ConverterCVT.AGE_GROUP_PEDIATRIC;
            } else if (cohortType.equalsIgnoreCase(BiolinccConverter.AGE_ALL)) {
                minAge = ConverterCVT.AGE_MIN_YEARS;
                maxAge = ConverterCVT.AGE_MAX_YEARS;

                // Assuming all doesn't include in utero
                ageGroup = ConverterUtils.getAgeGroupStr(EnumSet.of(ConverterCVT.AgeGroup.Pediatric,
                        ConverterCVT.AgeGroup.Adult, ConverterCVT.AgeGroup.OlderAdult));
            } else {
                this.writeLog("Unknown cohort type value: " + cohortType);
            }

            if (minAge != null) {
                study.setAttributeIfNotNull("minAge", minAge);
                study.setAttributeIfNotNull("minAgeUnit", ConverterCVT.AGE_UNIT_YEARS);
            }

            if (maxAge != null) {
                study.setAttributeIfNotNull("maxAge", maxAge);
                study.setAttributeIfNotNull("maxAgeUnit", ConverterCVT.AGE_UNIT_YEARS);
            }

            if (ageGroup != null) {
                study.setAttributeIfNotNull("ageGroup", ageGroup);
            }
        }
    }

    /**
     * TODO: unused
     * 
     * @param study
     * @param biolinccUrl
     * @param ctgUrls
     * @throws Exception
     */
    public void createAndStoreRegistryEntryDO(Item study, String biolinccUrl, List<String> ctgUrls)
            throws Exception {
        // Display title
        String studyTitle = ConverterUtils.getAttrValue(study, "title");
        String dotitle;
        if (!ConverterUtils.isBlankOrNull(studyTitle)) {
            dotitle = studyTitle + " - " + ConverterCVT.O_TITLE_REGISTRY_ENTRY;
        } else {
            dotitle = ConverterCVT.O_TITLE_REGISTRY_ENTRY;
        }

        /* BioLINCC Registry entry SO */
        // TODO
        // if (!ConverterUtils.isBlankOrNull(biolinccUrl)) {
        // this.createAndStoreClassItem(study, "StudyObject",
        // new String[][] { { "title", dotitle },
        // { "accessUrl", biolinccUrl },
        // { "accessType", ConverterCVT.O_ACCESS_TYPE_PUBLIC },
        // { "urlTargetType", ConverterCVT.O_RESOURCE_TYPE_WEB_TEXT },
        // { "type", ConverterCVT.O_TYPE_TRIAL_REGISTRY_ENTRY } });
        // }

        /* CTG Registry entry SOs */
        // TODO
        // for (String ctgUrl : ctgUrls) {
        // this.createAndStoreClassItem(study, "StudyObject",
        // new String[][] { { "title", dotitle },
        // { "accessUrl", ctgUrl },
        // { "accessType", ConverterCVT.O_ACCESS_TYPE_PUBLIC },
        // { "urlTargetType", ConverterCVT.O_RESOURCE_TYPE_WEB_TEXT },
        // { "type", ConverterCVT.O_TYPE_TRIAL_REGISTRY_ENTRY } });
        // }
    }

    /**
     * TODO
     * 
     * @param study
     * @param conclusions
     */
    public void parseConclusions(Item study, String conclusions) {
        if (!ConverterUtils.isGarbageValue(conclusions)) {
            conclusions = ConverterUtils.normaliseNotApplicable(conclusions);
            study.setAttributeIfNotNull("primaryOutcome", conclusions);
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param conditionsStr
     * @throws Exception
     */
    public void parseConditions(Item study, String conditionsStr) throws Exception {
        // TODO: match values with CT codes/ICD Codes
        if (!ConverterUtils.isBlankOrNull(conditionsStr)) {
            for (String c : conditionsStr.split(",")) {
                c = c.strip();
                if (ConverterUtils.isValidValue(c)) {
                    this.linkStudyToStudyCondition(study, c, null, null, null);
                }
            }
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param studyYearsStr
     * @throws Exception
     */
    public void parseStudyYears(Item study, String studyYearsStr, String studyPeriodStr) throws Exception {
        // TODO: studyPeriodStr is unused, usually more precise than study years but
        // somewhat free text

        if (!ConverterUtils.isBlankOrNull(studyYearsStr)) {
            Matcher mStudyYears = P_STUDY_YEARS.matcher(studyYearsStr);
            if (mStudyYears.matches()) {
                String startYear = mStudyYears.group(1);
                // TODO: for now setting start date as first day of year
                study.setAttribute("startDate", startYear + "-01-01");

                String endYear = mStudyYears.group(2);
                if (!endYear.equalsIgnoreCase(BiolinccConverter.STUDY_YEAR_ONGOING)) { // TODO: ongoing should be a
                                                                                       // valid value too
                    // TODO: for now setting end date as last day of year
                    study.setAttribute("endDate", endYear + "-12-31");
                }
            } else {
                this.writeLog("Failed to find study years in string: " + studyYearsStr);
            }
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param specificConsentRestrictions
     * @param commercialUseDataRestrictions
     * @param dataRestrictionsBasedOnAreaOfResearch
     * @param irbApprovalRequiredForData
     * @param studyOpenDateData
     * @throws Exception
     */
    public void parseClinicalDatasets(Item study, String specificConsentRestrictions,
            String commercialUseDataRestrictions,
            String dataRestrictionsBasedOnAreaOfResearch,
            String irbApprovalRequiredForData, String studyOpenDateData) throws Exception {

        // Publication year for IPD SO
        LocalDate publicationDate = null;
        String publicationYear = null;
        if (!ConverterUtils.isBlankOrNull(studyOpenDateData)) {
            publicationDate = ConverterUtils.parseDate(studyOpenDateData, ConverterUtils.P_DATE_M_D_Y_TIME);
            try {
                publicationYear = Integer.toString(publicationDate.getYear());
            } catch (Exception e) {
                this.writeLog("Failed to parse 'Study Open Date (Data)' date: " + studyOpenDateData);
            }
        }

        // Consent details
        StringBuilder consentDetailsSb = new StringBuilder();

        // Consent details: geographical restrictions for NIH data
        consentDetailsSb.append(
                "Geographical restrictions: NIH is prohibiting access to NIH Controlled-Access Data Repositories and associated data by institutions located in countries of concern. ");
        consentDetailsSb.append(
                "These countries include China (including Hong Kong and Macau), Russia, Iran, North Korea, Cuba, and Venezuela (NOT-OD-25-083). \n");

        // IRB approval details, See Table 3.1 here:
        // https://biolincc.nhlbi.nih.gov/media/BioLINCC_User_Guide_05Jan2026.pdf
        Boolean restrictIrb = ConverterUtils.booleanFromString(irbApprovalRequiredForData);
        consentDetailsSb.append("An Institutional Review Board from the applicant's institution must ");
        if (restrictIrb != null && restrictIrb) {
            consentDetailsSb.append("perform a review of the project and issue an approval. \n");
        } else {
            consentDetailsSb.append("declare that the research project is exempt from review. \n");
        }

        // Consent details: specific restrictions
        if (!ConverterUtils.isBlankOrNull(specificConsentRestrictions)
                && !specificConsentRestrictions.toLowerCase().startsWith("none")) {
            consentDetailsSb.append(specificConsentRestrictions);
        }

        // N/A normalisation
        commercialUseDataRestrictions = ConverterUtils.normaliseNotApplicable(commercialUseDataRestrictions);
        dataRestrictionsBasedOnAreaOfResearch = ConverterUtils
                .normaliseNotApplicable(dataRestrictionsBasedOnAreaOfResearch);

        /* IPD SO */
        // Note: Last updated date is on the BioLINCC website but not the data exported
        // TODO: access URL?
        // TODO: lang code en by default?
        // TODO: managingOrg NHLBI?
        this.createAndStoreClassItem(study, "IndividualParticipantData",
                new String[][] { { "publicationYear", publicationYear },
                        { "datePublished", publicationDate != null ? publicationDate.toString() : null },
                        { "accessType", ConverterCVT.O_ACCESS_TYPE_CASE_BY_CASE_DOWNLOAD },
                        { "restrictCommercial", commercialUseDataRestrictions },
                        { "restrictGeo", ConverterCVT.YES }, // See above
                        { "restrictResearchType", dataRestrictionsBasedOnAreaOfResearch },
                        { "consentDetails", consentDetailsSb.toString() } });
    }

    public void parseBiospecimen(Item study, String specificConsentRestrictions,
            String commercialUseSpecimenRestrictions,
            String nonGeneticUseSpecimenRestrictions, String geneticUseAreaOfResearchRestrictions,
            String geneticUseOfSpecimensAllowed, String materialTypes, String studyOpenDateSpecimens) throws Exception {

        // Publication year for Biospecimen SO
        LocalDate publicationDate = null;
        String publicationYear = null;
        if (!ConverterUtils.isBlankOrNull(studyOpenDateSpecimens)) {
            publicationDate = ConverterUtils.parseDate(studyOpenDateSpecimens, ConverterUtils.P_DATE_M_D_Y_TIME);
            try {
                publicationYear = Integer.toString(publicationDate.getYear());
            } catch (Exception e) {
                this.writeLog("Failed to parse 'Study Open Date (Specimens)' date: " + studyOpenDateSpecimens);
            }
        }

        // Consent details
        StringBuilder consentDetailsSb = new StringBuilder();

        // Consent details: geographical restrictions for NIH data
        consentDetailsSb.append(
                "Geographical restrictions: NIH is prohibiting access to NIH Controlled-Access Data Repositories and associated data by institutions located in countries of concern. ");
        consentDetailsSb.append(
                "These countries include China (including Hong Kong and Macau), Russia, Iran, North Korea, Cuba, and Venezuela (NOT-OD-25-083). \n");

        // Consent details: specific restrictions
        if (!ConverterUtils.isBlankOrNull(specificConsentRestrictions)
                && !specificConsentRestrictions.toLowerCase().startsWith("none")) {
            consentDetailsSb.append(specificConsentRestrictions);
        }

        // N/A normalisation
        commercialUseSpecimenRestrictions = ConverterUtils.normaliseNotApplicable(commercialUseSpecimenRestrictions);
        nonGeneticUseSpecimenRestrictions = ConverterUtils.normaliseNotApplicable(nonGeneticUseSpecimenRestrictions);
        geneticUseAreaOfResearchRestrictions = ConverterUtils
                .normaliseNotApplicable(geneticUseAreaOfResearchRestrictions);
        geneticUseOfSpecimensAllowed = ConverterUtils.normaliseNotApplicable(geneticUseOfSpecimensAllowed);

        /* Biosample */
        // Note: Last updated date is on the BioLINCC website but not the data exported
        // TODO: lang code en by default?
        // TODO: managingOrg NHLBI?
        // TODO: normalized values for yes / no / n/a?
        // Note: no primaryId (=no detectable duplicates), so no attempt to reuse
        // Biosample items
        Item biospecimenDO = this.createAndStoreClassItem(study, "Biosample",
                new String[][] { { "publicationYear", publicationYear },
                        { "datePublished", publicationDate != null ? publicationDate.toString() : null },
                        { "materialTypes", materialTypes },
                        { "accessType", ConverterCVT.O_ACCESS_TYPE_CASE_BY_CASE_DOWNLOAD },
                        { "restrictCommercial", commercialUseSpecimenRestrictions },
                        { "restrictGeo", ConverterCVT.YES }, // See above
                        { "restrictResearchTypeNonGenetic", nonGeneticUseSpecimenRestrictions },
                        { "restrictResearchTypeGenetic", geneticUseAreaOfResearchRestrictions },
                        { "geneticUseAllowed", geneticUseOfSpecimensAllowed },
                        { "consentDetails", consentDetailsSb.toString() } });
    }

    /**
     * TODO
     * 
     * @param study
     * @param networkStr
     * @throws Exception
     */
    public void parseNetwork(Item study, String networkStr) throws Exception {
        // TODO: contribType?
        if (ConverterUtils.isValidName(networkStr)) {
            this.createAndStoreClassItem(study, "Organisation",
                    new String[][] { { "name", networkStr }, { "type", ConverterCVT.ORG_TYPE_NETWORK } });
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param parentStudyContactEmail
     * @param parentStudyContactName
     * @throws Exception
     */
    public void parseStudyContact(Item study, String parentStudyContactEmail, String parentStudyContactName)
            throws Exception {
        if (ConverterUtils.isValidName(parentStudyContactName)) {
            this.createAndStoreClassItem(study, "Person",
                    new String[][] { { "fullName", parentStudyContactName },
                            { "email", ConverterUtils.getEmailFromString(parentStudyContactEmail) },
                            { "contribType", ConverterCVT.CONTRIB_TYPE_SCIENTIFIC_CONTACT } });
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param participantsStr
     */
    public void parseIEC(Item study, String participantsStr) {
        study.setAttributeIfNotNull("iec", participantsStr);
    }

    public void parsePublications(Item study, String publicationUrls, String publications) throws Exception {
        // Note: publications is unused (see wiki)
        if (!ConverterUtils.isBlankOrNull(publicationUrls)) {
            String[] urls = publicationUrls.split(", ");
            Matcher mUrl;
            String pubmedId;

            // TODO: log if doesn't match/check that it's an actual pubmed url?
            for (String url : urls) {
                mUrl = ConverterUtils.P_PUBMED_ID.matcher(url);
                if (mUrl.matches()) {
                    pubmedId = mUrl.group(1);
                    if (!ConverterUtils.isBlankOrNull(pubmedId)) {
                        this.createAndStoreClassItem(study, "Publication",
                                new String[][] { { "pubMedId", pubmedId } });
                    }
                } else {
                    this.writeLog("Failed to match PubMed ID in url: " + url);
                }
            }
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param studyWebsiteStr
     * @throws Exception
     */
    public void parseStudyWebsite(Item study, String studyWebsiteStr) throws Exception {
        // TODO: last updated
        // TODO: managing org?
        if (!ConverterUtils.isBlankOrNull(studyWebsiteStr)) {
            // TODO
            // this.createAndStoreClassItem(study, "StudyObject",
            // new String[][] { { "title", "Study (or clinical trial network)
            // website" },
            // { "accessUrl", studyWebsiteStr },
            // { "accessType", ConverterCVT.O_ACCESS_TYPE_PUBLIC },
            // { "type", ConverterCVT.O_TYPE_WEBSITE } });
        }
    }

    /**
     * TODO
     * 
     * @param study
     * @param studyTypeStr
     */
    public void parseStudyType(Item study, String studyTypeStr) {
        if (!ConverterUtils.isBlankOrNull(studyTypeStr)) {
            String type = null;

            if (studyTypeStr.equalsIgnoreCase(STUDY_TYPE_CLINICAL_TRIAL)) {
                type = ConverterCVT.TYPE_INTERVENTIONAL;
            } else if (studyTypeStr.equalsIgnoreCase(STUDY_TYPE_EPIDEMIOLOGY_STUDY)) {
                type = ConverterCVT.TYPE_OBSERVATIONAL;
            } else if (studyTypeStr.equalsIgnoreCase(STUDY_TYPE_MIXED)) { // TODO: could have a "mixed" value?
                type = ConverterCVT.UNKNOWN;
            } else if (studyTypeStr.equalsIgnoreCase(STUDY_TYPE_PROGRAM_EVALUATION)) {
                type = ConverterCVT.TYPE_OTHER;
            }

            if (type != null) {
                study.setAttribute("type", type);
            } else {
                this.writeLog("Unknown study type: " + studyTypeStr);
            }
        }
    }

    /**
     * Get field value from array of values using a field's position-lookup Map,
     * value is also cleaned.
     * 
     * @param lineValues the list of all values for a line in the data file
     * @param field      the name of the field to get the value of
     * @return the cleaned value of the field
     * @see //#cleanValue()
     */
    public String getAndCleanValue(String[] lineValues, String field) {
        // TODO: handle errors
        return this.cleanValue(lineValues[this.fieldsToInd.get(field)], true);
    }

    @Override
    public String cleanValue(String s, boolean strip) {
        if (strip) {
            return s.strip();
        }
        return s;
    }

    /**
     * TODO
     * 
     * @param fields
     * @return map of data file field names and their corresponding column index
     * @throws Exception
     */
    public Map<String, Integer> getHeaders(String[] fields) throws Exception {
        Map<String, Integer> fieldsToInd = new HashMap<String, Integer>();

        if (fields.length == 0) {
            throw new Exception("BioLINCC data file is empty (failed getting headers)");
        }

        for (int ind = 0; ind < fields.length; ind++) {
            if (ind == 0) {
                /*
                 * Opened file is passed to this function, so we can't change the encoding on
                 * read
                 * to handle the BOM \uFEFF leading character, we have to remove it ourselves.
                 * The character is read differently in Docker, so we match the header field
                 * name starting with a letter.
                 */
                Matcher mHeader = P_HEADER.matcher(fields[ind]);
                if (mHeader.find()) {
                    fieldsToInd.put(mHeader.group(0), ind);
                } else {
                    throw new Exception("Couldn't properly parse BioLINCC first header value: '" + fields[ind] + "'");
                }
            } else {
                fieldsToInd.put(fields[ind], ind);
            }
        }

        return fieldsToInd;
    }
}
