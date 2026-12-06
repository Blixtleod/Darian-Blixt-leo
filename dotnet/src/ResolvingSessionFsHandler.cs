/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using Microsoft.Copilot.Rpc;

namespace Microsoft.Copilot;

// Resolve only filesystem callbacks. Other callback groups must not activate the resolver.
internal sealed class ResolvingSessionFsHandler(Func<ISessionFsReadFileRangeHandler> resolve) : ISessionFsReadFileRangeHandler
{
    public Task<SessionFsReadFileResult> ReadFileAsync(SessionFsReadFileRequest request, CancellationToken cancellationToken = default)
        => resolve().ReadFileAsync(request, cancellationToken);

    public Task<SessionFsReadFileBytesResult> ReadFileBytesAsync(SessionFsReadFileBytesRequest request, CancellationToken cancellationToken = default)
        => resolve().ReadFileBytesAsync(request, cancellationToken);

    public Task<SessionFsReadFileRangeResult> ReadFileRangeAsync(SessionFsReadFileRangeRequest request, CancellationToken cancellationToken = default)
        => resolve().ReadFileRangeAsync(request, cancellationToken);

    public Task<SessionFsError?> WriteFileAsync(SessionFsWriteFileRequest request, CancellationToken cancellationToken = default)
        => resolve().WriteFileAsync(request, cancellationToken);

    public Task<SessionFsError?> WriteFileBytesAsync(SessionFsWriteFileBytesRequest request, CancellationToken cancellationToken = default)
        => resolve().WriteFileBytesAsync(request, cancellationToken);

    public Task<SessionFsError?> AppendFileAsync(SessionFsAppendFileRequest request, CancellationToken cancellationToken = default)
        => resolve().AppendFileAsync(request, cancellationToken);

    public Task<SessionFsExistsResult> ExistsAsync(SessionFsExistsRequest request, CancellationToken cancellationToken = default)
        => resolve().ExistsAsync(request, cancellationToken);

    public Task<SessionFsStatResult> StatAsync(SessionFsStatRequest request, CancellationToken cancellationToken = default)
        => resolve().StatAsync(request, cancellationToken);

    public Task<SessionFsError?> MkdirAsync(SessionFsMkdirRequest request, CancellationToken cancellationToken = default)
        => resolve().MkdirAsync(request, cancellationToken);

    public Task<SessionFsReaddirResult> ReaddirAsync(SessionFsReaddirRequest request, CancellationToken cancellationToken = default)
        => resolve().ReaddirAsync(request, cancellationToken);

    public Task<SessionFsReaddirWithTypesResult> ReaddirWithTypesAsync(SessionFsReaddirWithTypesRequest request, CancellationToken cancellationToken = default)
        => resolve().ReaddirWithTypesAsync(request, cancellationToken);

    public Task<SessionFsError?> RmAsync(SessionFsRmRequest request, CancellationToken cancellationToken = default)
        => resolve().RmAsync(request, cancellationToken);

    public Task<SessionFsError?> RenameAsync(SessionFsRenameRequest request, CancellationToken cancellationToken = default)
        => resolve().RenameAsync(request, cancellationToken);

    public Task<SessionFsSqliteQueryResult> SqliteQueryAsync(SessionFsSqliteQueryRequest request, CancellationToken cancellationToken = default)
        => resolve().SqliteQueryAsync(request, cancellationToken);

    public Task<SessionFsSqliteTransactionResult> SqliteTransactionAsync(SessionFsSqliteTransactionRequest request, CancellationToken cancellationToken = default)
        => resolve().SqliteTransactionAsync(request, cancellationToken);

    public Task<SessionFsSqliteExistsResult> SqliteExistsAsync(SessionFsSqliteExistsRequest request, CancellationToken cancellationToken = default)
        => resolve().SqliteExistsAsync(request, cancellationToken);
}
