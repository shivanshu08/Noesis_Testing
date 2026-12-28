export interface User {
  id: number;
  username: string;
  email: string;
  fullName: string;
  /** Role in the current application. */
  role: string;
  /** Role for managing accounts and the platform. */
  accountRole?: string;
  avatarUrl?: string;
  isLocked?: boolean;
  failedLoginAttempts?: number;
  lastLogin?: string;
  createdAt?: string;
  assignedScriptCount?: number;
  platformAccess?: PlatformId[];
}

export type PlatformId = 'test-automation' | 'csd-studio' | 'tenant-provisioning';

export interface LoginRequest {
  username: string;
  password: string;
  platform?: PlatformId;
  environment?: string;
  mfaCode?: string;
}

export interface ScriptAssignmentEntry {
  scriptId: number;
  scriptName: string;
  assignedAt: string;
  assignedByName: string | null;
}

export interface UserAssignments {
  userId: number;
  username: string;
  fullName: string;
  role: string;
  assignments: ScriptAssignmentEntry[];
}

export interface LoginResponse {
  token: string;
  user: User;
}

export interface RegisterRequest {
  username: string;
  email: string;
  password: string;
  fullName: string;
}

export interface Script {
  id: number;
  name: string;
  className: string;
  methodName?: string;
  categoryId: number;
  categoryName: string;
  categoryIcon: string;
  categoryColor: string;
  description?: string;
  filePath: string;
  configFile?: string;
  isActive: boolean;
  tags: string[];
  createdAt: string;
  lastRunAt?: string;
  lastRunStatus?: string;
  isFlaky?: boolean;
  recentRunCount?: number;
  recentPassedCount?: number;
  recentFailedCount?: number;
  recentFailureRate?: number;
  flakyScore?: number;
  assignedUsers?: Array<{
    id: number;
    username: string;
    fullName: string;
  }>;
  assignedUserCount?: number;
  dependencies?: number[];
  dependencyCount?: number;
  dependentCount?: number;
}

export interface ScriptCategory {
  id: number;
  name: string;
  description?: string;
  icon: string;
  color: string;
  sortOrder: number;
  scriptCount: number;
}

export interface ScriptConfigurationResource {
  type: 'java_config' | 'json' | 'attachment' | 'data_file' | string;
  reference: string;
  resolvedPath?: string | null;
  existsOnDisk: boolean;
  sourceKind?: 'parser' | 'persisted' | string;
  metadata?: Record<string, unknown>;
}

export interface ScriptConfigurationRun {
  runId: number;
  runName: string;
  runStatus: string;
  scriptStatus: string;
  environment: string;
  startedAt?: string | null;
  completedAt?: string | null;
  runDurationMs?: number | null;
  scriptDurationMs?: number | null;
  triggeredBy?: string | null;
  runMetadata?: ExecutionRun['runMetadata'];
}

export interface ScriptConfigurationEditableFile {
  path: string;
  fileType: 'yaml' | 'json' | string;
  reference: string;
  sourceType: 'java_config' | 'json' | 'attachment' | 'data_file' | string;
  existsOnDisk: boolean;
  fileSizeBytes?: number | null;
  lastModifiedAt?: string | null;
}

export interface ScriptConfigurationFileContent {
  path: string;
  fileName: string;
  fileType: 'yaml' | 'json' | string;
  reference?: string;
  fileSizeBytes?: number | null;
  lastModifiedAt?: string | null;
  content: string;
}

export interface ScriptConfigurationChangeLog {
  id: number;
  scriptId: number;
  filePath: string;
  fileName: string;
  fileType: string;
  changedBy: string;
  changedAt: string;
  changeSummary?: {
    changedLines?: number;
    modifiedLines?: number;
    addedLines?: number;
    removedLines?: number;
    beforeLineCount?: number;
    afterLineCount?: number;
    algorithmVersion?: number;
    isApproximate?: boolean;
    primaryChange?: {
      line?: number;
      beforeLine?: number | null;
      afterLine?: number | null;
      before?: string;
      after?: string;
      kind?: 'modified' | 'added' | 'removed' | string;
    };
    preview?: Array<{
      line: number;
      before: string;
      after: string;
      beforeLine?: number | null;
      afterLine?: number | null;
      kind?: 'modified' | 'added' | 'removed' | string;
    }>;
  } | Record<string, unknown>;
}

export interface ScriptConfigurationChangeLogDetail extends ScriptConfigurationChangeLog {
  previousContent: string;
  updatedContent: string;
}

export interface ScriptConfigurationDetail {
  script: {
    id: number;
    name: string;
    className: string;
    methodName?: string | null;
    categoryId: number;
    categoryName: string;
    categoryIcon: string;
    categoryColor: string;
    description?: string | null;
    filePath: string;
    resolvedFilePath?: string | null;
    configFile?: string | null;
    isActive: boolean;
    tags?: string[];
    createdAt: string;
    updatedAt?: string | null;
    createdBy?: string | null;
  };
  yaml: {
    stepNames: string[];
    steps: string[];
    previewLines: string[];
    lineCount: number;
    fileSizeBytes?: number;
    lastModifiedAt?: string | null;
    sourceAvailable: boolean;
    sourceReadError?: string | null;
  };
  resources: {
    yamlFiles: ScriptConfigurationResource[];
    jsonFiles: ScriptConfigurationResource[];
    attachments: ScriptConfigurationResource[];
    dataFiles: ScriptConfigurationResource[];
  };
  editableFiles?: ScriptConfigurationEditableFile[];
  execution: {
    totalRuns: number;
    passedRuns: number;
    failedRuns: number;
    errorRuns: number;
    skippedRuns: number;
    passRate: number;
    stabilityScore: number;
    uniqueExecutors: number;
    averageScriptDurationMs?: number | null;
    lastRun?: ScriptConfigurationRun | null;
    recentRuns: ScriptConfigurationRun[];
  };
  recentFileChanges?: ScriptConfigurationChangeLog[];
  artifacts: Array<{
    id: number;
    runId: number;
    artifactType: string;
    fileName: string;
    storedPath?: string | null;
    fileSizeBytes?: number | null;
    mimeType?: string | null;
    createdAt?: string | null;
    runName?: string | null;
    runStatus?: string | null;
    runStartedAt?: string | null;
  }>;
  generatedAt?: string;
}

export interface TestSuite {
  id: number;
  name: string;
  description?: string;
  isParallel: boolean;
  threadCount: number;
  tags?: string[];
  createdBy?: string;
  scriptCount?: number;
  unavailableScriptCount?: number;
  scripts?: SuiteScript[];
  lastRunId?: number;
  lastRunStatus?: string;
  lastRunAt?: string;
  createdAt: string;
  updatedAt?: string;
}

export interface SuiteScript {
  id: number;
  name: string;
  className: string;
  categoryName: string;
  categoryColor: string;
  executionOrder: number;
  isActive?: boolean;
  filePath?: string;
}

export interface SuiteAuditLog {
  id: number;
  timestamp: string;
  action: string;
  severity: string;
  status: string;
  message: string;
  actor: string;
  userId?: number | null;
  suiteId?: number | null;
  suiteName?: string | null;
  operation?: string | null;
  changedParts?: string[];
  requestId?: string | null;
  httpMethod?: string | null;
  httpPath?: string | null;
  httpStatus?: number | null;
  metadata?: Record<string, unknown>;
}

/** When the result of a run is emailed, and to whom. */
export interface ResultMail {
  when: 'always' | 'failed' | 'passed' | 'never';
  recipients: string[];
  attachReports: boolean;
}

/** Limits and suggestions for the run and schedule dialogs. */
export interface ExecutionOptions {
  maxParallel: number;
  mailEnabled: boolean;
  people: { name: string; email: string }[];
}

/** One script that is live in its own browser. */
export interface ExecutionLane {
  scriptId: number;
  name: string;
  browser: number;
  startedAt?: string;
  status: 'running' | 'pausing' | 'paused' | 'stopping';
  pauseSupported: boolean;
  checkpoint?: { phase?: string; step?: number; total?: number; name?: string };
}

export interface ExecutionRun {
  id: number;
  runName: string;
  runType: string;
  suiteId?: number;
  status: 'queued' | 'running' | 'paused' | 'passed' | 'failed' | 'error' | 'stopped';
  /** Place in the run queue, starting at 1, while the run is waiting. */
  queuePosition?: number;
  totalScripts: number;
  passedCount: number;
  failedCount: number;
  errorCount: number;
  skippedCount: number;
  durationMs?: number;
  environment: string;
  configXml?: string;
  runMetadata?: {
    executionSource?: 'git' | 'local';
    gitRepoUrl?: string | null;
    gitRepoName?: string | null;
    gitBranch?: string | null;
    gitCommit?: string;
    workspaceDirty?: boolean | null;
    previousRunId?: number;
    yamlChanges?: {scriptId: number; name: string; previousRunId: number}[];
    environmentCheck?: {status: string; target?: string; url?: string; httpStatus?: number; latencyMs?: number};
    appUrl?: string | null;
    workspacePath?: string;
    suiteFilePath?: string;
    suiteFileName?: string;
    engine?: string;
    sourceRunId?: number;
    mode?: string;
    target?: string;
    /** How many browsers the run may use at the same time. */
    parallel?: number;
    lanes?: ExecutionLane[];
    /** True while scripts that have not started are held back. */
    holding?: boolean;
    activeScriptId?: number;
    pauseSupported?: boolean;
    pauseRequested?: boolean;
    checkpoint?: { phase: string; step: number; total: number; name: string };
    reportsDirectory?: string;
    environment?: string | null;
    certificateHardeningStatus?: string;
    certificateHardeningMessage?: string;
    startedAt?: string;
    completedAt?: string;
    finalStatus?: string;
    exitCode?: number | null;
    resultSummary?: {
      passed: number;
      failed: number;
      errors: number;
      skipped: number;
    };
    artifactCount?: number;
  };
  resultMail?: ResultMail | null;
  triggeredBy?: string;
  startedAt?: string;
  completedAt?: string;
  createdAt: string;
  results?: ExecutionResult[];
  failureGroups?: FailureGroup[];
}

export interface ExecutionResult {
  id: number;
  scriptId: number;
  scriptName: string;
  className: string;
  status: string;
  durationMs?: number;
  errorMessage?: string;
  blockedByScriptId?: number;
  blockedByName?: string;
  failureDetails?: {
    stepId?: string;
    stepName?: string;
    phase?: string;
    message?: string;
    traceArtifactId?: number;
    screenshotArtifactId?: number;
  };
  logOutput?: string;
  startedAt?: string;
  completedAt?: string;
  isFlaky?: boolean;
  recentRunCount?: number;
  recentPassedCount?: number;
  recentFailedCount?: number;
  recentFailureRate?: number;
  flakyScore?: number;
}

export interface ScenarioValidationIssue {
  scriptId: number;
  file: string;
  line?: number;
  message: string;
}

export interface RetryExecutionPlan {
  revision: string;
  options: { target: string; headless: boolean; mode: string };
  scripts: {
    scriptId: number;
    name: string;
    reason: 'failed' | 'blocked' | 'prerequisite';
    blockedByScriptId?: number;
    yamlRevision: 'same' | 'changed' | 'unknown';
  }[];
}

export interface FailureGroup {
  signature: string;
  message: string;
  count: number;
  scriptIds: number[];
  scriptNames: string[];
}

export interface ExecutionLog {
  id?: number;
  runId: number;
  scriptId?: number | null;
  level: string;
  message: string;
  timestamp: string;
}

export interface DashboardStats {
  totalScripts: number;
  totalRuns: number;
  recentRuns: number;
  passRate: number;
  runningCount: number;
  recentHistory: { date: string; status: string; count: number }[];
  categoryStats: { name: string; color: string; count: number }[];
  scenarioAttention?: {
    scriptId: number;
    name: string;
    recentRuns: number;
    recentPassed: number;
    recentFailed: number;
    failureRate: number;
    averageDurationMs: number;
    previousAverageDurationMs: number;
    outcomeChanges: number;
  }[];
}

export interface ScheduledRun {
  id: number;
  name: string;
  suiteId?: number;
  scriptIds?: number[];
  cronExpression: string;
  description?: string;
  isActive: boolean;
  environment: string;
  isOneTime?: boolean;
  lastRunAt?: string;
  nextRunAt?: string;
  createdBy?: number;
  createdByName?: string;
  canManage?: boolean;
  createdAt: string;
}

export interface ExecutionArtifact {
  id: number;
  runId: number;
  scriptId?: number;
  artifactType: 'html' | 'pdf' | 'xml' | 'log' | 'other' | string;
  fileName: string;
  fileSizeBytes?: number;
  mimeType?: string;
  /** The file itself is kept in the database, not only on the server disk. */
  storedInDatabase?: boolean;
  createdAt: string;
}
