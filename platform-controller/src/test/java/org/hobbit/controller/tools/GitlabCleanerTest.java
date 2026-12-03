package org.hobbit.controller.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.sun.net.httpserver.HttpServer;
import org.gitlab.api.GitlabAPI;
import org.gitlab.api.GitlabAPIException;
import org.gitlab.api.models.GitlabBranch;
import org.gitlab.api.models.GitlabProject;
import org.gitlab.api.models.GitlabRepositoryFile;
import org.gitlab.api.models.GitlabRepositoryTree;
import org.gitlab.api.models.GitlabTag;
import org.hobbit.controller.tools.GitlabCleaner.Classification;
import org.hobbit.controller.tools.GitlabCleaner.CleanupReport;
import org.hobbit.controller.tools.GitlabCleaner.RegistryRepository;
import org.hobbit.controller.tools.GitlabCleaner.RegistryTag;
import org.hobbit.controller.tools.GitlabCleaner.ScanStatus;
import org.junit.Test;

public class GitlabCleanerTest {

    private static final long DAY_MILLIS = 24L * 60L * 60L * 1000L;
    private static final long NOW_MILLIS = 1735689600000L;

    @Test
    public void dryRunIsEnabledByDefaultAndNeverInvokesDeletionApi() {
        // This project is intentionally a candidate so the test exercises the deletion boundary, not just retention.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(1, "missing-files", "main", false));

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertTrue(cleaner.isDryRun());
        assertTrue(report.isDryRun());
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(0, report.getRetainedCount());
        assertEquals(0, report.getDeletedCount());
        assertTrue("dry-run must never call deleteProject", cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void executeModeDeletesOnlyProjectsClassifiedAsCandidates() {
        // Execute mode receives one candidate and two independently protected projects.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(1, "missing-files", "main", false),
                project(2, "image", null, true),
                project(3, "system", "main", false));
        cleaner.projectsWithContainerImages.add(2);
        cleaner.projectsWithSystemDescriptor.add(3);
        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertFalse(report.isDryRun());
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(2, report.getRetainedCount());
        assertEquals(Arrays.asList(1), cleaner.deleteRequests);
        assertEquals(1, report.getDeletedCount());
        assertEquals(0, report.getDeletionFailureCount());
        assertEquals(Classification.RETAINED_CONTAINER_IMAGES,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_DESCRIPTOR,
                report.getProjectsToRetain().get(1).getClassification());
    }

    @Test
    public void missingDescriptorsReportedByGitlabAreDeletionCandidates() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(7, "missing-files", "main", false));

        cleaner.run("unused", "unused");

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(Integer.valueOf(7), report.getProjectsForDeletion().get(0).getProjectId());
        assertEquals("group/missing-files", report.getProjectsForDeletion().get(0).getProjectName());
        assertEquals(Classification.DELETION_CANDIDATE,
                report.getProjectsForDeletion().get(0).getClassification());
    }

    @Test
    public void fileNotFoundExceptionMeansDescriptorIsAbsent() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(9, "file-not-found", "main", false));
        cleaner.projectsWithFileNotFound.add(9);

        cleaner.run("unused", "unused");

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(Integer.valueOf(9), report.getProjectsForDeletion().get(0).getProjectId());
    }

    @Test
    public void realGitlabClientMapsHttp404AccordingToRequestType() throws Exception {
        // java-gitlab-api 4.1.1 passes through direct-request 404s but wraps paginated-request 404s.
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();

        try {
            GitlabAPI api = GitlabAPI.connect("http://127.0.0.1:" + server.getAddress().getPort(), "test-token");
            GitlabProject project = project(90, "http-404", "main", false);

            try {
                api.getRepositoryFile(project, "system.ttl", "main");
                fail("Expected a direct file request to pass through FileNotFoundException");
            } catch (FileNotFoundException expected) {
                // Expected for a direct HTTP 404 in java-gitlab-api 4.1.1.
            }

            assertPaginated404IsWrapped(() -> api.getBranches(project));
            assertPaginated404IsWrapped(() -> api.getTags(project));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void benchmarkDescriptorIsRetainedInExecuteMode() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(8, "benchmark", "main", false));
        cleaner.projectsWithBenchmarkDescriptor.add(8);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(1, report.getRetainedCount());
        assertEquals(Classification.RETAINED_DESCRIPTOR,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue("benchmark projects must never call deleteProject", cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void apiFailureProducesUncertainRetentionEvenInExecuteMode() {
        // Both failure points must stop execute mode before it can call the deletion API.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(10, "branch-error", "main", false),
                project(11, "file-error", "main", false));
        cleaner.projectsWithBranchFailure.add(10);
        cleaner.projectsWithFileFailure.add(11);
        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(2, report.getRetainedCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(1).getClassification());
        assertTrue("uncertain projects must never call deleteProject", cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void descriptorAuthorizationFailureIsUncertain() {
        // A 403 must not be confused with a 404 and therefore cannot prove descriptor absence.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(33, "forbidden-file", "main", false));
        cleaner.projectsWithFileAuthorizationFailure.add(33);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void mismatchedDescriptorFilenameIsUncertainAndNeverDeleted() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(41, "mismatched-file", "main", false));
        cleaner.projectsWithMismatchedFileName.add(41);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue("a mismatched descriptor response must never call deleteProject", cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void uploadedContainerImagesAreRetainedEvenWhenRegistryFlagIsDisabled() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(20, "container-image", "main", false));
        cleaner.projectsWithContainerImages.add(20);
        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getRetainedCount());
        assertEquals(Classification.RETAINED_CONTAINER_IMAGES,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void verifiedEmptyRepositoryIsDeletionCandidate() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(23, "empty", null, false));
        cleaner.projectsWithEmptyRepository.add(23);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(Arrays.asList(23), cleaner.deleteRequests);
    }

    @Test
    public void missingReportedDefaultBranchWithNoRefsIsVerifiedEmpty() {
        // Empty GitLab projects may still report "main" even though that branch does not exist.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(34, "stale-default-branch", "main", false));
        cleaner.projectsWithMissingReportedDefaultBranch.add(34);
        cleaner.projectsWithEmptyRepository.add(34);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(Arrays.asList(34), cleaner.deleteRequests);
    }

    @Test
    public void missingReportedDefaultBranchWithBranchesOrTagsIsUncertain() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(35, "branch-exists", "main", false),
                project(36, "tag-exists", "main", false));
        cleaner.projectsWithMissingReportedDefaultBranch.add(35);
        cleaner.projectsWithMissingReportedDefaultBranch.add(36);
        cleaner.projectsWithEmptyRepository.add(36);
        cleaner.projectsWithRepositoryTag.add(36);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(2, report.getRetainedCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(1).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void missingReportedDefaultBranchVerificationFailureIsUncertain() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(37, "reference-failure", "main", false),
                project(38, "null-references", "main", false),
                project(39, "tag-failure", "main", false));
        cleaner.projectsWithMissingReportedDefaultBranch.add(37);
        cleaner.projectsWithMissingReportedDefaultBranch.add(38);
        cleaner.projectsWithMissingReportedDefaultBranch.add(39);
        cleaner.projectsWithReferenceFailure.add(37);
        cleaner.projectsWithNullReferenceInformation.add(38);
        cleaner.projectsWithEmptyRepository.add(39);
        cleaner.projectsWithTagFailure.add(39);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(3, report.getRetainedCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(1).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(2).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void recentProjectIsRetainedAndOldProjectCanBeDeleted() {
        GitlabProject recentProject = project(24, "recent", "main", false);
        recentProject.setCreatedAt(new Date(NOW_MILLIS - (6L * DAY_MILLIS)));
        GitlabProject oldProject = project(25, "old", "main", true);
        StubGitlabCleaner cleaner = new StubGitlabCleaner(recentProject, oldProject);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(1, report.getDeletionCandidateCount());
        assertEquals(1, report.getRetainedCount());
        assertEquals(Classification.RETAINED_RECENT,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Arrays.asList(25), cleaner.deleteRequests);
    }

    @Test
    public void missingOrInvalidCreationTimestampIsUncertain() {
        GitlabProject missingTimestamp = project(26, "missing-created-at", "main", false);
        missingTimestamp.setCreatedAt(null);
        GitlabProject futureTimestamp = project(27, "future-created-at", "main", false);
        futureTimestamp.setCreatedAt(new Date(NOW_MILLIS + DAY_MILLIS));
        StubGitlabCleaner cleaner = new StubGitlabCleaner(missingTimestamp, futureTimestamp);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(2, report.getRetainedCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(1).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void registryApiFailureIsUncertain() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(28, "registry-error", "main", false));
        cleaner.projectsWithRegistryFailure.add(28);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void registryRepositoryWithoutVisibleTagsIsUncertain() {
        // An existing registry repository is retained when the API cannot conclusively prove image absence.
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(29, "untagged-registry", "main", true));
        cleaner.projectsWithUntaggedRegistryRepository.add(29);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void missingDefaultBranchIsUncertainAndNeverDeleted() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(21, "null-branch", null, false),
                project(22, "blank-branch", "  ", false));

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(0, report.getDeletionCandidateCount());
        assertEquals(2, report.getRetainedCount());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(1).getClassification());
        assertEquals(2, cleaner.branchRequests);
        assertTrue("incomplete branch metadata must never call deleteProject", cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void missingDefaultBranchReferenceFailureIsUncertain() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(32, "reference-error", null, false));
        cleaner.projectsWithReferenceFailure.add(32);

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(Classification.RETAINED_UNCERTAIN,
                report.getProjectsToRetain().get(0).getClassification());
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    @Test
    public void failedProjectScanIsDistinctFromSuccessfulEmptyScan() {
        StubGitlabCleaner successfulCleaner = new StubGitlabCleaner();
        successfulCleaner.run("unused", "unused");

        CleanupReport successfulReport = successfulCleaner.getLastReport();
        assertEquals(ScanStatus.SUCCESS, successfulReport.getScanStatus());
        assertTrue(successfulReport.isScanSuccessful());
        assertEquals(0, successfulReport.getTotalCount());
        assertNull(successfulReport.getScanFailureReason());

        StubGitlabCleaner failedCleaner = new StubGitlabCleaner();
        failedCleaner.projectListFailure = true;
        failedCleaner.run("unused", "unused");

        CleanupReport failedReport = failedCleaner.getLastReport();
        assertEquals(ScanStatus.FAILED, failedReport.getScanStatus());
        assertFalse(failedReport.isScanSuccessful());
        assertEquals(0, failedReport.getTotalCount());
        assertTrue(failedReport.getScanFailureReason().contains("simulated project list failure"));
        assertTrue(failedCleaner.deleteRequests.isEmpty());
    }

    @Test
    public void deletionFailuresAreCountedAndDoNotStopOtherDeletions() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(
                project(30, "delete-error", "main", false),
                project(31, "delete-success", "main", false));
        cleaner.projectsWithDeletionFailure.add(30);
        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--execute" }, cleaner);

        CleanupReport report = cleaner.getLastReport();
        assertEquals(Arrays.asList(30, 31), cleaner.deleteRequests);
        assertEquals(1, report.getDeletedCount());
        assertEquals(1, report.getDeletionFailureCount());
    }

    @Test
    public void unsupportedCommandLineOptionDoesNotRunCleaner() {
        StubGitlabCleaner cleaner = new StubGitlabCleaner(project(40, "empty", null, false));

        GitlabCleaner.runFromCommandLine(new String[] { "unused", "unused", "--force" }, cleaner);

        assertTrue(cleaner.isDryRun());
        assertEquals(0, cleaner.projectRequests);
        assertTrue(cleaner.deleteRequests.isEmpty());
    }

    private static GitlabProject project(int id, String name, String defaultBranch, Boolean registryEnabled) {
        GitlabProject project = new GitlabProject();
        project.setId(id);
        project.setName(name);
        project.setNameWithNamespace("group/" + name);
        project.setDefaultBranch(defaultBranch);
        project.setContainerRegistryEnabled(registryEnabled);
        project.setCreatedAt(new Date(NOW_MILLIS - (8L * DAY_MILLIS)));
        return project;
    }

    private static void assertPaginated404IsWrapped(Runnable request) {
        try {
            request.run();
            fail("Expected paginated HTTP 404 to be wrapped");
        } catch (UncheckedIOException expected) {
            assertTrue(expected.getCause() instanceof FileNotFoundException);
        }
    }

    private static final class StubGitlabCleaner extends GitlabCleaner {
        private final List<GitlabProject> projects;
        private final Set<Integer> projectsWithSystemDescriptor = new HashSet<>();
        private final Set<Integer> projectsWithBenchmarkDescriptor = new HashSet<>();
        private final Set<Integer> projectsWithBranchFailure = new HashSet<>();
        private final Set<Integer> projectsWithMissingReportedDefaultBranch = new HashSet<>();
        private final Set<Integer> projectsWithFileFailure = new HashSet<>();
        private final Set<Integer> projectsWithFileNotFound = new HashSet<>();
        private final Set<Integer> projectsWithFileAuthorizationFailure = new HashSet<>();
        private final Set<Integer> projectsWithMismatchedFileName = new HashSet<>();
        private final Set<Integer> projectsWithReferenceFailure = new HashSet<>();
        private final Set<Integer> projectsWithTagFailure = new HashSet<>();
        private final Set<Integer> projectsWithNullReferenceInformation = new HashSet<>();
        private final Set<Integer> projectsWithRepositoryTag = new HashSet<>();
        private final Set<Integer> projectsWithDeletionFailure = new HashSet<>();
        private final Set<Integer> projectsWithContainerImages = new HashSet<>();
        private final Set<Integer> projectsWithUntaggedRegistryRepository = new HashSet<>();
        private final Set<Integer> projectsWithEmptyRepository = new HashSet<>();
        private final Set<Integer> projectsWithRegistryFailure = new HashSet<>();
        private final List<Integer> deleteRequests = new ArrayList<>();
        private boolean projectListFailure;
        private int projectRequests;
        private int branchRequests;

        private StubGitlabCleaner(GitlabProject... projects) {
            this.projects = Arrays.asList(projects);
        }

        @Override
        protected GitlabAPI connect(String url, String token) {
            return null;
        }

        @Override
        protected List<GitlabProject> getProjects(GitlabAPI api) throws IOException {
            ++projectRequests;
            if (projectListFailure) {
                throw new IOException("simulated project list failure");
            }
            return projects;
        }

        @Override
        protected GitlabBranch getBranch(GitlabProject project, String branchName, GitlabAPI api) throws IOException {
            ++branchRequests;
            if (projectsWithBranchFailure.contains(project.getId())) {
                throw new IOException("simulated branch lookup failure");
            }
            if (projectsWithMissingReportedDefaultBranch.contains(project.getId())) {
                throw new FileNotFoundException("simulated missing reported default branch");
            }
            GitlabBranch branch = new GitlabBranch();
            branch.setName(branchName);
            return branch;
        }

        @Override
        protected GitlabRepositoryFile getRepositoryFile(GitlabProject project, String fileName, String branchName,
                GitlabAPI api) throws IOException {
            if (projectsWithFileFailure.contains(project.getId())) {
                throw new IOException("simulated file lookup failure");
            }
            if (projectsWithFileNotFound.contains(project.getId())) {
                throw new FileNotFoundException("simulated HTTP 404");
            }
            if (projectsWithFileAuthorizationFailure.contains(project.getId())) {
                throw new GitlabAPIException("forbidden", 403, null);
            }
            if (projectsWithMismatchedFileName.contains(project.getId())) {
                GitlabRepositoryFile file = new GitlabRepositoryFile();
                file.setFileName("not-" + fileName);
                return file;
            }
            if (projectsWithSystemDescriptor.contains(project.getId()) && "system.ttl".equals(fileName)) {
                GitlabRepositoryFile file = new GitlabRepositoryFile();
                file.setFileName(fileName);
                return file;
            }
            if (projectsWithBenchmarkDescriptor.contains(project.getId()) && "benchmark.ttl".equals(fileName)) {
                GitlabRepositoryFile file = new GitlabRepositoryFile();
                file.setFileName(fileName);
                return file;
            }
            throw new GitlabAPIException("file not found", 404, null);
        }

        @Override
        protected List<GitlabRepositoryTree> getRepositoryTree(GitlabProject project, String branchName,
                GitlabAPI api) {
            if (projectsWithEmptyRepository.contains(project.getId())) {
                return Collections.emptyList();
            }
            return Arrays.asList(new GitlabRepositoryTree());
        }

        @Override
        protected List<GitlabBranch> getBranches(GitlabProject project, GitlabAPI api) throws IOException {
            ++branchRequests;
            if (projectsWithReferenceFailure.contains(project.getId())) {
                throw new IOException("simulated repository reference lookup failure");
            }
            if (projectsWithNullReferenceInformation.contains(project.getId())) {
                return null;
            }
            if (projectsWithEmptyRepository.contains(project.getId())) {
                return Collections.emptyList();
            }
            GitlabBranch branch = new GitlabBranch();
            branch.setName("main");
            return Arrays.asList(branch);
        }

        @Override
        protected List<GitlabTag> getTags(GitlabProject project, GitlabAPI api) throws IOException {
            if (projectsWithTagFailure.contains(project.getId())) {
                throw new IOException("simulated tag lookup failure");
            }
            if (projectsWithNullReferenceInformation.contains(project.getId())) {
                return null;
            }
            if (projectsWithRepositoryTag.contains(project.getId())) {
                GitlabTag tag = new GitlabTag();
                tag.setName("v1");
                return Arrays.asList(tag);
            }
            return Collections.emptyList();
        }

        @Override
        protected List<RegistryRepository> getRegistryRepositories(GitlabProject project, GitlabAPI api)
                throws IOException {
            if (projectsWithRegistryFailure.contains(project.getId())) {
                throw new IOException("simulated registry lookup failure");
            }
            if (projectsWithContainerImages.contains(project.getId())
                    || projectsWithUntaggedRegistryRepository.contains(project.getId())) {
                RegistryRepository repository = new RegistryRepository();
                repository.setId(project.getId());
                return Arrays.asList(repository);
            }
            return Collections.emptyList();
        }

        @Override
        protected List<RegistryTag> getRegistryTags(GitlabProject project, RegistryRepository repository,
                GitlabAPI api) {
            if (projectsWithUntaggedRegistryRepository.contains(project.getId())) {
                return Collections.emptyList();
            }
            RegistryTag tag = new RegistryTag();
            tag.setName("latest");
            return Arrays.asList(tag);
        }

        @Override
        protected long currentTimeMillis() {
            return NOW_MILLIS;
        }

        @Override
        protected void deleteProject(GitlabProject project, GitlabAPI api) throws IOException {
            deleteRequests.add(project.getId());
            if (projectsWithDeletionFailure.contains(project.getId())) {
                throw new IOException("simulated deletion failure");
            }
        }
    }
}
