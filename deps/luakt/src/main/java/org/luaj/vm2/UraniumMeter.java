package org.luaj.vm2;

/**
 * Per-script instruction meter implementing Uranium execution budgeting (C-1):
 * - Hook fires every <= 16 instructions (HOOK_INTERVAL = 16)
 * - Default budget = 500 instructions per callback
 * - Final partial interval is charged on callback exit (e.g., 7 instructions -> 16 charged)
 */
public final class UraniumMeter {
    public static final int DEFAULT_BUDGET = 500;
    public static final int HOOK_INTERVAL = 16;

    public int remainingBudget = DEFAULT_BUDGET;
    public int instructionsSinceHook = 0;
    public int totalExecutedInstructions = 0;
    private int unbilledInstructions = 0;
    private int callDepth = 0;
    private boolean budgetExceeded = false;

    public void beginCallback(int budget) {
        this.remainingBudget = budget;
        this.instructionsSinceHook = 0;
        this.totalExecutedInstructions = 0;
        this.unbilledInstructions = 0;
        this.callDepth = 0;
        this.budgetExceeded = false;
    }

    public boolean isBudgetExceeded() {
        return budgetExceeded;
    }

    public void onCall() {
        if (budgetExceeded || remainingBudget <= 0) {
            budgetExceeded = true;
            throw new BudgetExceededLuaError("Execution budget exceeded.");
        }
        callDepth++;
    }

    public void onInstruction() {
        if (budgetExceeded) {
            throw new BudgetExceededLuaError("Execution budget exceeded.");
        }
        unbilledInstructions++;
        totalExecutedInstructions++;
        if (unbilledInstructions >= HOOK_INTERVAL) {
            instructionsSinceHook += HOOK_INTERVAL;
            remainingBudget -= HOOK_INTERVAL;
            unbilledInstructions = 0;
            if (remainingBudget <= 0) {
                budgetExceeded = true;
                throw new BudgetExceededLuaError("Execution budget exceeded.");
            }
        }
    }

    public void onReturn() {
        if (callDepth > 0) {
            callDepth--;
        }
        if (callDepth == 0 && unbilledInstructions > 0) {
            instructionsSinceHook += HOOK_INTERVAL;
            remainingBudget -= HOOK_INTERVAL;
            unbilledInstructions = 0;
        }
    }

    public void endCallback() {
        if (unbilledInstructions > 0) {
            instructionsSinceHook += HOOK_INTERVAL;
            remainingBudget -= HOOK_INTERVAL;
            unbilledInstructions = 0;
        }
        callDepth = 0;
    }
}
