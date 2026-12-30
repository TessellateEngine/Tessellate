package org.luaj.vm2;

/**
 * Thrown by [UraniumMeter] when a Lua callback exceeds its instruction budget.
 * Never swallowed by pcall/xpcall so runaway scripts cannot trap budget enforcement.
 */
public class BudgetExceededLuaError extends LuaError {
    private static final long serialVersionUID = 1L;

    public BudgetExceededLuaError(String message) {
        super(message);
    }
}
