public class PromptLedger {

    private final String approvedUnderstanding;
    private String mergedPrepareGuidance = "";
    private String latestPlanGuidance = "";

    public PromptLedger(String approvedUnderstanding) {
        this.approvedUnderstanding = approvedUnderstanding;
    }

    public String getApprovedUnderstanding() {
        return approvedUnderstanding;
    }

    public String getMergedPrepareGuidance() {
        return mergedPrepareGuidance;
    }

    public void setMergedPrepareGuidance(String mergedPrepareGuidance) {
        this.mergedPrepareGuidance = (mergedPrepareGuidance == null) ? "" : mergedPrepareGuidance.trim();
    }

    public String getLatestPlanGuidance() {
        return latestPlanGuidance;
    }

    public void setLatestPlanGuidance(String latestPlanGuidance) {
        this.latestPlanGuidance = (latestPlanGuidance == null) ? "" : latestPlanGuidance.trim();
    }

    public String buildPrepareContext(String currentRelevantItems, String guidance) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== APPROVED UNDERSTANDING ===\n").append(approvedUnderstanding).append("\n\n");

        if (currentRelevantItems != null && !currentRelevantItems.isBlank()) {
            sb.append("=== CURRENT RELEVANT ITEMS LIST ===\n").append(currentRelevantItems).append("\n\n");
        }

        if (guidance != null && !guidance.isBlank()) {
            sb.append("=== GUIDANCE FOR RELEVANT ITEMS LIST ===\n").append(guidance).append("\n\n");
        }

        return sb.toString().trim();
    }

    public String buildPlanContext(String relevantItems, String latestPlan, String planGuidance) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== APPROVED UNDERSTANDING ===\n").append(approvedUnderstanding).append("\n\n");
        sb.append("=== RELEVANT ITEMS ===\n").append(relevantItems).append("\n\n");

        if (latestPlan != null && !latestPlan.isBlank()) {
            sb.append("=== LATEST PLAN ===\n").append(latestPlan).append("\n\n");
        }

        if (planGuidance != null && !planGuidance.isBlank()) {
            sb.append("=== GUIDANCE FOR LATEST PLAN ===\n").append(planGuidance).append("\n\n");
        }

        return sb.toString().trim();
    }

    public String buildExecuteContext(
            String sharedContract,
            DiffAndPatchManager.PlanStep step,
            String stepDependencies,
            String readOnlyBefore,
            String targetSlice,
            String readOnlyAfter,
            String verifyFeedback) {

        StringBuilder sb = new StringBuilder();

        if (sharedContract != null && !sharedContract.isBlank()) {
            sb.append("=== SHARED CONTRACT ===\n").append(sharedContract).append("\n\n");
        }

        sb.append("=== STEP TO EXECUTE ===\n")
          .append("STEP NUMBER: ").append(step.stepNumber).append("\n")
          .append("ACTION: ").append(step.actionType).append("\n")
          .append("FILE: ").append(step.file).append("\n")
          .append("TARGET: ").append(step.targetName).append("\n")
          .append("LINES: ").append(step.startLine).append("-").append(step.endLine).append("\n")
          .append("GOAL: ").append(step.conceptualChange).append("\n\n");

        if (stepDependencies != null && !stepDependencies.isBlank()) {
            sb.append("=== STEP DEPENDENCIES ===\n").append(stepDependencies).append("\n\n");
        }

        if (verifyFeedback != null && !verifyFeedback.isBlank()) {
            sb.append("=== PREVIOUS VERIFICATION ISSUES TO FIX ===\n").append(verifyFeedback).append("\n\n");
        }

        if (readOnlyBefore != null && !readOnlyBefore.isBlank()) {
            sb.append("=== READ-ONLY CONTEXT BEFORE (DO NOT REPEAT IN OUTPUT) ===\n")
              .append(readOnlyBefore).append("\n\n");
        }

        if (step.actionType == DiffAndPatchManager.ActionType.MODIFY) {
            sb.append("=== TARGET CODE SLICE TO REPLACE (LINES ")
              .append(step.startLine).append("-").append(step.endLine).append(") ===\n")
              .append(targetSlice).append("\n\n");
        }

        if (readOnlyAfter != null && !readOnlyAfter.isBlank()) {
            sb.append("=== READ-ONLY CONTEXT AFTER (DO NOT REPEAT IN OUTPUT) ===\n")
              .append(readOnlyAfter).append("\n\n");
        }

        return sb.toString().trim();
    }

    public String buildVerifyContext(String approvedPlanText, String diffsText) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== APPROVED PLAN ===\n").append(approvedPlanText).append("\n\n");
        sb.append("=== CHANGE FILES (GIT DIFFS) ===\n").append(diffsText).append("\n\n");
        return sb.toString().trim();
    }

    public String buildVerifyStepContext(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String stepDiffText) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== GENERAL PLAN (SHARED CONTRACT) ===\n").append(generalPlan).append("\n\n");
        sb.append("=== PLANNED STEP TO VERIFY ===\n")
          .append("STEP ").append(step.stepNumber)
          .append(" [").append(step.actionType).append("] ")
          .append(step.file).append(" (").append(step.targetName).append(") ")
          .append("[Lines ").append(step.startLine).append("-").append(step.endLine).append("]\n")
          .append("GOAL: ").append(step.conceptualChange).append("\n\n");
        sb.append("=== STEP DIFF ===\n").append(stepDiffText).append("\n\n");
        return sb.toString().trim();
    }

    public String buildVerifyIntegrationContext(String fullApprovedPlan, String perStepFindings) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== FULL APPROVED PLAN ===\n").append(fullApprovedPlan).append("\n\n");
        sb.append("=== PER-STEP VERIFICATION FINDINGS & IMPLEMENTED SIGNATURES ===\n")
          .append(perStepFindings).append("\n\n");
        return sb.toString().trim();
    }
}