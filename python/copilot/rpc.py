"""Public re-export of the JSON-RPC request/response types.

These types are auto-generated from the Copilot CLI protocol schemas. This
module is the stable public access point so callers can write
``copilot.rpc.SessionUpdateOptionsParams`` without depending on the internal
``copilot._generated`` package layout.
"""

from ._generated.rpc import *  # noqa: F401, F403
from ._generated.rpc import (
    BuiltinToolInputSchemaType as UIElicitationSchemaType,  # noqa: F401
)
from ._generated.rpc import Model, _AgentMetadataModel
from ._generated.rpc import (
    SessionFsReaddirWithTypesEntryType as SessionFSReaddirWithTypesEntryType,  # noqa: F401
)
from ._generated.rpc import __all__ as _generated_all
from ._generated.session_events import PermissionDecisionSource
from .provider_configuration import to_saved_provider_configuration

__all__ = [
    *_generated_all,
    "PermissionDecisionSource",
    "UIElicitationSchemaType",
    "to_saved_provider_configuration",
]


def _to_agent_metadata_model(model: Model) -> _AgentMetadataModel:
    """Convert a model returned by ``CopilotClient.list_models`` for metadata generation.

    :meta private:
    """
    supports = model.capabilities.supports
    return _AgentMetadataModel(
        id=model.id,
        name=model.name,
        vendor=model.vendor,
        billing_multiplier=model.billing.multiplier if model.billing is not None else None,
        reasoning_efforts=model.supported_reasoning_efforts,
        adaptive_thinking=supports.adaptive_thinking if supports is not None else None,
    )
