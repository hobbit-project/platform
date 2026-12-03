package org.hobbit.controller.tools;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.gitlab.api.GitlabAPI;
import org.gitlab.api.GitlabAPIException;
import org.gitlab.api.models.GitlabBranch;
import org.gitlab.api.models.GitlabProject;
import org.gitlab.api.models.GitlabRepositoryFile;
import org.gitlab.api.models.GitlabRepositoryTree;
import org.gitlab.api.models.GitlabTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Identifies old, unused GitLab projects that unnecessarily increase the work performed by HOBBIT project scans.
 * This tool cleans projects only; GitLab user accounts are outside its scope.
 *
 * <p>A project is retained when {@code system.ttl} or {@code benchmark.ttl} exists at the root of its default
 * branch. File existence is sufficient: descriptor contents are neither parsed nor validated. Projects with
 * uploaded container images are also retained, even when they have no descriptor. Projects created less than
 * seven days ago are protected.</p>
 *
 * <p>Classification is deliberately fail-safe. Missing, incomplete, or unreliable GitLab information causes a
 * project to be retained instead of deleted. The cleaner runs in dry-run mode by default; deletion is possible only
 * when the command line includes the explicit {@code --execute} argument.</p>
 */
public class GitlabCleaner {

    private static final Logger LOGGER = LoggerFactory.getLogger(GitlabCleaner.class);
    private static final long PROJECT_PROTECTION_PERIOD_MILLIS = 7L * 24L * 60L * 60L * 1000L;

    private boolean dryRun = true;
    private CleanupReport lastReport = CleanupReport.notRun(true);

    public GitlabCleaner() {
        super();
    }

    public boolean isDryRun() {
        return dryRun;
    }

    private void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    public CleanupReport getLastReport() {
        return lastReport;
    }

    public void run(String url, String token) {
        final GitlabAPI api = connect(url, token);
        lastReport = clean(api);
    }

    protected GitlabAPI connect(String url, String token) {
        return GitlabAPI.connect(url, token);
    }

    protected CleanupReport clean(GitlabAPI api) {
        LOGGER.info("Requesting projects...");

        final List<GitlabProject> gitProjects;
        try {
            gitProjects = getProjects(api);
        } catch (Exception e) {
            LOGGER.error("Could not retrieve GitLab projects. No projects will be deleted.", e);
            CleanupReport report = CleanupReport.failed(dryRun,
                    "project list request failed: " + exceptionMessage(e));
            logCleanupSummary(report);
            return report;
        }

        if (gitProjects == null) {
            LOGGER.error("GitLab returned no project list. No projects will be deleted.");
            CleanupReport report = CleanupReport.failed(dryRun, "GitLab returned no project list");
            logCleanupSummary(report);
            return report;
        }

        List<ProjectClassification> projectsForDeletion = new ArrayList<>();
        List<ProjectClassification> projectsToRetain = new ArrayList<>();

        for (GitlabProject project : gitProjects) {
            ProjectClassification classification = classifyProject(project, api);
            if (classification.getClassification() == Classification.DELETION_CANDIDATE) {
                projectsForDeletion.add(classification);
            } else {
                projectsToRetain.add(classification);
            }
        }

        logClassifications("Projects identified for deletion", projectsForDeletion);
        logClassifications("Projects retained", projectsToRetain);
        LOGGER.info("Classification summary: total={}, deletion candidates={}, retained={}, dryRun={}",
                gitProjects.size(), projectsForDeletion.size(), projectsToRetain.size(), dryRun);

        int deletedCount = 0;
        int deletionFailureCount = 0;
        // Only projects that passed every classification safeguard are allowed to reach the deletion API.
        for (ProjectClassification classification : projectsForDeletion) {
            GitlabProject project = classification.getProject();
            if (dryRun) {
                LOGGER.info("DRY RUN: would delete project id={} name={}", classification.getProjectId(),
                        classification.getProjectName());
                continue;
            }

            try {
                LOGGER.info("Deleting project id={} name={}...", classification.getProjectId(),
                        classification.getProjectName());
                deleteProject(project, api);
                // GitLab may complete deletion asynchronously; this counts accepted API requests, not physical removal.
                ++deletedCount;
            } catch (Exception e) {
                ++deletionFailureCount;
                LOGGER.error("Could not delete project id=" + classification.getProjectId() + " name="
                        + classification.getProjectName() + ".", e);
            }
        }

        CleanupReport report = new CleanupReport(projectsForDeletion, projectsToRetain, dryRun, deletedCount,
                deletionFailureCount, ScanStatus.SUCCESS, null);
        logCleanupSummary(report);
        return report;
    }

    protected List<GitlabProject> getProjects(GitlabAPI api) throws IOException {
        return api.getProjects();
    }

    protected void deleteProject(GitlabProject project, GitlabAPI api) throws IOException {
        api.deleteProject(project.getId());
    }

    protected GitlabBranch getBranch(GitlabProject project, String branchName, GitlabAPI api) throws IOException {
        return api.getBranch(project, branchName);
    }

    protected GitlabRepositoryFile getRepositoryFile(GitlabProject project, String fileName, String branchName,
            GitlabAPI api) throws IOException {
        return api.getRepositoryFile(project, fileName, branchName);
    }

    protected List<GitlabRepositoryTree> getRepositoryTree(GitlabProject project, String branchName, GitlabAPI api)
            throws IOException {
        return api.getRepositoryTree(project, null, branchName, false);
    }

    protected List<GitlabBranch> getBranches(GitlabProject project, GitlabAPI api) throws IOException {
        return api.getBranches(project);
    }

    protected List<GitlabTag> getTags(GitlabProject project, GitlabAPI api) throws IOException {
        return api.getTags(project);
    }

    protected List<RegistryRepository> getRegistryRepositories(GitlabProject project, GitlabAPI api)
            throws IOException {
        String path = "/projects/" + project.getId() + "/registry/repositories";
        return api.retrieve().getAll(path, RegistryRepository[].class);
    }

    protected List<RegistryTag> getRegistryTags(GitlabProject project, RegistryRepository repository, GitlabAPI api)
            throws IOException {
        String path = "/projects/" + project.getId() + "/registry/repositories/" + repository.getId() + "/tags";
        return api.retrieve().getAll(path, RegistryTag[].class);
    }

    protected long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    /**
     * Applies the fail-safe project policy. A project becomes a deletion candidate only when all required checks
     * conclusively allow deletion. {@link Classification#RETAINED_UNCERTAIN} represents incomplete or unreliable
     * evidence and prevents an API problem from being interpreted as permission to delete.
     */
    protected ProjectClassification classifyProject(GitlabProject project, GitlabAPI api) {
        if (project == null) {
            return new ProjectClassification(null, Classification.RETAINED_UNCERTAIN,
                    "project information is missing");
        }
        if (project.getId() == null) {
            return new ProjectClassification(project, Classification.RETAINED_UNCERTAIN,
                    "project ID is missing");
        }

        RepositoryInspection repositoryInspection = inspectRepository(project, api);
        if (repositoryInspection.status == RepositoryStatus.DESCRIPTOR_PRESENT) {
            return new ProjectClassification(project, Classification.RETAINED_DESCRIPTOR,
                    repositoryInspection.reason);
        }

        AgeInspection ageInspection = inspectAge(project);
        if (ageInspection.status == AgeStatus.RECENT) {
            return new ProjectClassification(project, Classification.RETAINED_RECENT, ageInspection.reason);
        }
        if (ageInspection.status == AgeStatus.UNCERTAIN) {
            return new ProjectClassification(project, Classification.RETAINED_UNCERTAIN, ageInspection.reason);
        }

        ImageInspection imageInspection = inspectContainerImages(project, api);
        if (imageInspection.status == ImageStatus.PRESENT) {
            return new ProjectClassification(project, Classification.RETAINED_CONTAINER_IMAGES,
                    imageInspection.reason);
        }
        if (imageInspection.status == ImageStatus.UNCERTAIN) {
            return new ProjectClassification(project, Classification.RETAINED_UNCERTAIN, imageInspection.reason);
        }

        if (repositoryInspection.status == RepositoryStatus.UNCERTAIN) {
            return new ProjectClassification(project, Classification.RETAINED_UNCERTAIN,
                    repositoryInspection.reason);
        }
        if (repositoryInspection.status == RepositoryStatus.EMPTY) {
            return new ProjectClassification(project, Classification.DELETION_CANDIDATE,
                    "verified empty repository with no uploaded container images; project is at least 7 days old");
        }
        return new ProjectClassification(project, Classification.DELETION_CANDIDATE,
                "no system.ttl or benchmark.ttl descriptor or uploaded container images; "
                        + "project is at least 7 days old");
    }

    /**
     * Legacy compatibility helper whose result now means that the project passed every deletion-candidate check.
     */
    protected boolean isSpamProject(GitlabProject project, GitlabAPI api) {
        return classifyProject(project, api).getClassification() == Classification.DELETION_CANDIDATE;
    }

    /**
     * Legacy compatibility helper. Despite its name, this checks for the absence of the two protected descriptors,
     * not the absence of every repository file; uncertain inspections return {@code false}.
     */
    protected boolean hasNoFile(GitlabProject project, GitlabAPI api) {
        RepositoryStatus status = inspectRepository(project, api).status;
        return (status == RepositoryStatus.EMPTY) || (status == RepositoryStatus.NO_DESCRIPTOR);
    }

    /**
     * Inspects the reported default branch for protected descriptors and repository contents. A missing or invalid
     * branch is not evidence that the repository is empty: GitLab can report a name such as {@code main} for an empty
     * project. In that case repository references are verified separately.
     */
    private RepositoryInspection inspectRepository(GitlabProject project, GitlabAPI api) {
        String defaultBranch = project.getDefaultBranch();
        if ((defaultBranch == null) || ("".equals(defaultBranch.trim()))) {
            return inspectRepositoryReferences(project, api, "default branch is missing");
        }

        final GitlabBranch branch;
        try {
            branch = getBranch(project, defaultBranch, api);
        } catch (FileNotFoundException e) {
            return inspectRepositoryReferences(project, api,
                    "reported default branch " + defaultBranch + " was not found");
        } catch (GitlabAPIException e) {
            if (e.getResponseCode() == 404) {
                return inspectRepositoryReferences(project, api,
                        "reported default branch " + defaultBranch + " was not found");
            }
            return RepositoryInspection.uncertain("could not inspect default branch: " + exceptionMessage(e));
        } catch (Exception e) {
            return RepositoryInspection.uncertain("could not inspect default branch: " + exceptionMessage(e));
        }
        if ((branch == null) || (branch.getName() == null) || ("".equals(branch.getName().trim()))) {
            return RepositoryInspection.uncertain("default branch information is incomplete");
        }

        FileInspection systemFile = inspectFile("system.ttl", project, branch, api);
        if (systemFile.status == FileStatus.PRESENT) {
            return RepositoryInspection.descriptorPresent("system.ttl descriptor is present");
        }
        if (systemFile.status == FileStatus.UNCERTAIN) {
            return RepositoryInspection.uncertain(systemFile.reason);
        }

        FileInspection benchmarkFile = inspectFile("benchmark.ttl", project, branch, api);
        if (benchmarkFile.status == FileStatus.PRESENT) {
            return RepositoryInspection.descriptorPresent("benchmark.ttl descriptor is present");
        }
        if (benchmarkFile.status == FileStatus.UNCERTAIN) {
            return RepositoryInspection.uncertain(benchmarkFile.reason);
        }

        try {
            List<GitlabRepositoryTree> repositoryTree = getRepositoryTree(project, branch.getName(), api);
            if (repositoryTree == null) {
                return RepositoryInspection.uncertain("GitLab returned no repository tree");
            }
            if (repositoryTree.isEmpty()) {
                return RepositoryInspection.empty("repository tree is empty");
            }
            return RepositoryInspection.noDescriptor("repository contains files but no HOBBIT descriptor");
        } catch (Exception e) {
            return RepositoryInspection.uncertain("could not inspect repository tree: " + exceptionMessage(e));
        }
    }

    /**
     * Verifies repository emptiness when the reported default branch is absent or cannot be found. Both authenticated
     * branch and tag requests must succeed and return empty lists. Any reference or uncertain response causes
     * retention because the reported default branch may merely be stale.
     */
    private RepositoryInspection inspectRepositoryReferences(GitlabProject project, GitlabAPI api,
            String branchIssue) {
        try {
            List<GitlabBranch> branches = getBranches(project, api);
            List<GitlabTag> tags = getTags(project, api);
            if ((branches == null) || (tags == null)) {
                return RepositoryInspection.uncertain(
                        branchIssue + "; GitLab returned incomplete repository reference information");
            }
            if (branches.isEmpty() && tags.isEmpty()) {
                return RepositoryInspection.empty(branchIssue + "; repository has no branches or tags");
            }
            return RepositoryInspection.uncertain(
                    branchIssue + "; repository branches or tags exist");
        } catch (Exception e) {
            return RepositoryInspection.uncertain(
                    branchIssue + "; could not verify repository references: " + exceptionMessage(e));
        }
    }

    /**
     * Legacy compatibility helper for checking one protected descriptor without parsing its contents.
     */
    protected boolean hasFile(String fileName, GitlabProject project, GitlabBranch branch, GitlabAPI api) {
        return inspectFile(fileName, project, branch, api).status == FileStatus.PRESENT;
    }

    /**
     * Checks only whether a descriptor exists; its contents are intentionally not read or validated. A genuine HTTP
     * 404 confirms absence, while authorization failures, server errors, and unexpected responses remain uncertain.
     * {@code java-gitlab-api} 4.1.1 may expose a direct 404 as {@link FileNotFoundException}, so both that exception
     * and its {@link GitlabAPIException} representation are supported.
     */
    private FileInspection inspectFile(String fileName, GitlabProject project, GitlabBranch branch, GitlabAPI api) {
        try {
            GitlabRepositoryFile file = getRepositoryFile(project, fileName, branch.getName(), api);
            if ((file != null) && fileName.equals(file.getFileName())) {
                return FileInspection.present();
            }
            return FileInspection.uncertain("GitLab returned incomplete information for " + fileName);
        } catch (FileNotFoundException e) {
            return FileInspection.absent();
        } catch (GitlabAPIException e) {
            if (e.getResponseCode() == 404) {
                return FileInspection.absent();
            }
            return FileInspection.uncertain("could not inspect " + fileName + ": " + exceptionMessage(e));
        } catch (Exception e) {
            return FileInspection.uncertain("could not inspect " + fileName + ": " + exceptionMessage(e));
        }
    }

    /**
     * Legacy compatibility helper. Despite its name, this returns {@code true} only when the registry inspection
     * conclusively reports no registry repositories; uncertain inspections return {@code false}.
     */
    protected boolean hasNoImage(GitlabProject project, GitlabAPI api) {
        return inspectContainerImages(project, api).status == ImageStatus.ABSENT;
    }

    /**
     * Enforces the seven-day grace period. A missing timestamp or one in the future cannot establish that the project
     * is old enough, so either condition produces an uncertain result and therefore retention.
     */
    private AgeInspection inspectAge(GitlabProject project) {
        Date createdAt = project.getCreatedAt();
        if (createdAt == null) {
            return AgeInspection.uncertain("project creation timestamp is missing");
        }

        long ageMillis = currentTimeMillis() - createdAt.getTime();
        if (ageMillis < 0L) {
            return AgeInspection.uncertain("project creation timestamp is in the future");
        }
        if (ageMillis < PROJECT_PROTECTION_PERIOD_MILLIS) {
            return AgeInspection.recent("project was created less than 7 days ago");
        }
        return AgeInspection.old();
    }

    /**
     * Checks registry repositories and their tags instead of relying on the registry-enabled project flag, which does
     * not prove that images were uploaded. A repository with no visible tags is retained as uncertain because the API
     * response does not conclusively establish that no image data exists.
     */
    private ImageInspection inspectContainerImages(GitlabProject project, GitlabAPI api) {
        try {
            List<RegistryRepository> repositories = getRegistryRepositories(project, api);
            if (repositories == null) {
                return ImageInspection.uncertain("GitLab returned no container registry repository list");
            }
            if (repositories.isEmpty()) {
                return ImageInspection.absent();
            }

            for (RegistryRepository repository : repositories) {
                if ((repository == null) || (repository.getId() == null)) {
                    return ImageInspection.uncertain("container registry repository information is incomplete");
                }
                List<RegistryTag> tags = getRegistryTags(project, repository, api);
                if (tags == null) {
                    return ImageInspection.uncertain("GitLab returned no container image tag list");
                }
                if (!tags.isEmpty()) {
                    return ImageInspection.present("uploaded container image tags are present");
                }
            }
            return ImageInspection.uncertain(
                    "container registry repositories exist but uploaded image absence cannot be verified");
        } catch (Exception e) {
            return ImageInspection.uncertain("could not inspect uploaded container images: " + exceptionMessage(e));
        }
    }

    private void logClassifications(String title, List<ProjectClassification> classifications) {
        LOGGER.info("{} ({}):", title, classifications.size());
        for (ProjectClassification classification : classifications) {
            LOGGER.info("  id={} name={} classification={} reason={}", classification.getProjectId(),
                    classification.getProjectName(), classification.getClassification(), classification.getReason());
        }
    }

    private void logCleanupSummary(CleanupReport report) {
        LOGGER.info("Cleanup summary: scanStatus={}, total={}, deletion candidates={}, retained={}, deleted={}, "
                + "deletion failures={}, dryRun={}", report.getScanStatus(), report.getTotalCount(),
                report.getDeletionCandidateCount(), report.getRetainedCount(), report.getDeletedCount(),
                report.getDeletionFailureCount(), report.isDryRun());
    }

    private static String exceptionMessage(Exception e) {
        String message = e.getMessage();
        return (message == null) || message.trim().isEmpty() ? e.getClass().getSimpleName() : message;
    }

    public enum Classification {
        DELETION_CANDIDATE,
        RETAINED_DESCRIPTOR,
        RETAINED_CONTAINER_IMAGES,
        RETAINED_RECENT,
        RETAINED_UNCERTAIN
    }

    public enum ScanStatus {
        NOT_RUN,
        SUCCESS,
        FAILED
    }

    public static final class ProjectClassification {
        private final GitlabProject project;
        private final Classification classification;
        private final String reason;

        private ProjectClassification(GitlabProject project, Classification classification, String reason) {
            this.project = project;
            this.classification = classification;
            this.reason = reason;
        }

        public GitlabProject getProject() {
            return project;
        }

        public Integer getProjectId() {
            return project == null ? null : project.getId();
        }

        public String getProjectName() {
            if (project == null) {
                return "<unknown>";
            }
            if ((project.getNameWithNamespace() != null) && !project.getNameWithNamespace().trim().isEmpty()) {
                return project.getNameWithNamespace();
            }
            if ((project.getName() != null) && !project.getName().trim().isEmpty()) {
                return project.getName();
            }
            return "<unknown>";
        }

        public Classification getClassification() {
            return classification;
        }

        public String getReason() {
            return reason;
        }
    }

    public static final class CleanupReport {
        private final List<ProjectClassification> projectsForDeletion;
        private final List<ProjectClassification> projectsToRetain;
        private final boolean dryRun;
        private final int deletedCount;
        private final int deletionFailureCount;
        private final ScanStatus scanStatus;
        private final String scanFailureReason;

        private CleanupReport(List<ProjectClassification> projectsForDeletion,
                List<ProjectClassification> projectsToRetain, boolean dryRun, int deletedCount,
                int deletionFailureCount, ScanStatus scanStatus, String scanFailureReason) {
            this.projectsForDeletion = Collections.unmodifiableList(new ArrayList<>(projectsForDeletion));
            this.projectsToRetain = Collections.unmodifiableList(new ArrayList<>(projectsToRetain));
            this.dryRun = dryRun;
            this.deletedCount = deletedCount;
            this.deletionFailureCount = deletionFailureCount;
            this.scanStatus = scanStatus;
            this.scanFailureReason = scanFailureReason;
        }

        private static CleanupReport notRun(boolean dryRun) {
            return new CleanupReport(Collections.<ProjectClassification>emptyList(),
                    Collections.<ProjectClassification>emptyList(), dryRun, 0, 0, ScanStatus.NOT_RUN, null);
        }

        private static CleanupReport failed(boolean dryRun, String failureReason) {
            return new CleanupReport(Collections.<ProjectClassification>emptyList(),
                    Collections.<ProjectClassification>emptyList(), dryRun, 0, 0, ScanStatus.FAILED, failureReason);
        }

        public List<ProjectClassification> getProjectsForDeletion() {
            return projectsForDeletion;
        }

        public List<ProjectClassification> getProjectsToRetain() {
            return projectsToRetain;
        }

        public int getTotalCount() {
            return projectsForDeletion.size() + projectsToRetain.size();
        }

        public int getDeletionCandidateCount() {
            return projectsForDeletion.size();
        }

        public int getRetainedCount() {
            return projectsToRetain.size();
        }

        public boolean isDryRun() {
            return dryRun;
        }

        /**
         * Returns the number of deletion requests accepted by the GitLab API. GitLab may schedule the corresponding
         * projects for later deletion, so this value does not guarantee completed physical removal.
         */
        public int getDeletedCount() {
            return deletedCount;
        }

        public int getDeletionFailureCount() {
            return deletionFailureCount;
        }

        public ScanStatus getScanStatus() {
            return scanStatus;
        }

        public boolean isScanSuccessful() {
            return scanStatus == ScanStatus.SUCCESS;
        }

        public String getScanFailureReason() {
            return scanFailureReason;
        }
    }

    private enum RepositoryStatus {
        DESCRIPTOR_PRESENT,
        EMPTY,
        NO_DESCRIPTOR,
        UNCERTAIN
    }

    private static final class RepositoryInspection {
        private final RepositoryStatus status;
        private final String reason;

        private RepositoryInspection(RepositoryStatus status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        private static RepositoryInspection descriptorPresent(String reason) {
            return new RepositoryInspection(RepositoryStatus.DESCRIPTOR_PRESENT, reason);
        }

        private static RepositoryInspection empty(String reason) {
            return new RepositoryInspection(RepositoryStatus.EMPTY, reason);
        }

        private static RepositoryInspection noDescriptor(String reason) {
            return new RepositoryInspection(RepositoryStatus.NO_DESCRIPTOR, reason);
        }

        private static RepositoryInspection uncertain(String reason) {
            return new RepositoryInspection(RepositoryStatus.UNCERTAIN, reason);
        }
    }

    private enum AgeStatus {
        RECENT,
        OLD,
        UNCERTAIN
    }

    private static final class AgeInspection {
        private final AgeStatus status;
        private final String reason;

        private AgeInspection(AgeStatus status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        private static AgeInspection recent(String reason) {
            return new AgeInspection(AgeStatus.RECENT, reason);
        }

        private static AgeInspection old() {
            return new AgeInspection(AgeStatus.OLD, "project is at least 7 days old");
        }

        private static AgeInspection uncertain(String reason) {
            return new AgeInspection(AgeStatus.UNCERTAIN, reason);
        }
    }

    private enum ImageStatus {
        PRESENT,
        ABSENT,
        UNCERTAIN
    }

    private static final class ImageInspection {
        private final ImageStatus status;
        private final String reason;

        private ImageInspection(ImageStatus status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        private static ImageInspection present(String reason) {
            return new ImageInspection(ImageStatus.PRESENT, reason);
        }

        private static ImageInspection absent() {
            return new ImageInspection(ImageStatus.ABSENT, "no container registry repositories are present");
        }

        private static ImageInspection uncertain(String reason) {
            return new ImageInspection(ImageStatus.UNCERTAIN, reason);
        }
    }

    private enum FileStatus {
        PRESENT,
        ABSENT,
        UNCERTAIN
    }

    private static final class FileInspection {
        private final FileStatus status;
        private final String reason;

        private FileInspection(FileStatus status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        private static FileInspection present() {
            return new FileInspection(FileStatus.PRESENT, "file is present");
        }

        private static FileInspection absent() {
            return new FileInspection(FileStatus.ABSENT, "file is absent");
        }

        private static FileInspection uncertain(String reason) {
            return new FileInspection(FileStatus.UNCERTAIN, reason);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class RegistryRepository {
        private Integer id;

        public RegistryRepository() {
        }

        public Integer getId() {
            return id;
        }

        public void setId(Integer id) {
            this.id = id;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class RegistryTag {
        private String name;

        public RegistryTag() {
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    static void runFromCommandLine(String[] args, GitlabCleaner cleaner) {
        if ((args.length < 2) || (args.length > 3) || ((args.length == 3) && !"--execute".equals(args[2]))) {
            System.err.println("Error: wrong usage. Expected:\n <gitlab-url> <security-token> [--execute]");
            System.err.println("Without --execute the cleaner performs a dry run and never deletes projects.");
            return;
        }
        String url = args[0];
        String token = args[1];

        cleaner.setDryRun(args.length != 3);
        cleaner.run(url, token);
    }

    public static void main(String[] args) {
        runFromCommandLine(args, new GitlabCleaner());
    }
}
