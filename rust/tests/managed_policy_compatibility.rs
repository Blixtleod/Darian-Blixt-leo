#![cfg(test)]

use copilot_sdk::rpc::PermissionsEvaluateManagedPolicyResult;

#[test]
fn managed_policy_result_preserves_existing_struct_literals() {
    let result = PermissionsEvaluateManagedPolicyResult {
        bypass_permissions_disabled: false,
        permission_rules_active: true,
        policy_undetermined: false,
    };

    assert!(result.permission_rules_active);
}
