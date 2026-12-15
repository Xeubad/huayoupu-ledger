"""手写验收向量。数值均为分，符号采用账户账面方向。"""


def inspections(image_bytes, original_bytes):
    rows = []

    def add(source, *, case=None, inputs=None, **expect):
        rows.append(dict(id=case or source, source=source, inputs=inputs or {}, expect=expect))

    old_missing = ['monthlyBudgetCents', 'categoryOrder', 'resultPopup', 'merchantChoices',
                   'forgottenThrough', 'confirmedAliases', 'categoryArchive']
    for version in range(1, 10):
        missing = old_missing + ['merchantProfiles', 'histories', 'reimbursement']
        present = ['records']
        if version == 1:
            missing.extend(['accounts', 'customCategories'])
        else:
            present.extend(['accounts', 'customCategories'])
        if version < 8:
            missing.append('transfers')
        else:
            present.append('transfers')
        add(f'v{version}', version=version, missing=missing, present=present,
            assetCents=None if version == 1 else 80000, transferCount=None if version < 8 else 0,
            recordTotals={'POSTED.EXPENSE': [1, 3000]}, merchantCount=None)
    add('explicitEmpty', version=9, missing=old_missing, merchantCount=0,
        present=['merchantProfiles', 'histories', 'reimbursement', 'transfers'])
    add('adjusted', assetCents=80000, linkedNetCents=60000,
        recordTotals={'POSTED.INCOME': [1, 63000], 'POSTED.EXPENSE': [1, 3000]})
    refund = dict(originalCents=10000, refundedCents=3000, netCents=7000, count=1)
    transfer = dict(count=1, amountCents=4000, fromUid='A', toUid='B', fromEffect=-4000, toEffect=-4000)
    add('refund', refunds=refund, recordTotals={'POSTED.EXPENSE': [1, 7000]})
    add('transfer', transfers=transfer, assetCents=80000, liabilityCents=12000, recordCount=0)
    add('liability', liabilityCents=12000, linkedNetCents=3000)
    add('duplicateBill', duplicateRecords=1, recordTotals={'POSTED.EXPENSE': [1, 3000]})
    counts = {'POSTED.INCOME': [1, 63000], 'POSTED.EXPENSE': [2, 10000], 'REVIEW.EXPENSE': [1, 900]}
    rich = dict(assetCents=80000, liabilityCents=12000, netAssetsCents=68000, recordTotals=counts,
                refunds=refund, transfers=transfer, merchantCount=None,
                media=dict(uniqueFiles=2, references=3, duplicateReferences=1, missing=0,
                           bytes=image_bytes + original_bytes, referencedBytes=2 * image_bytes + original_bytes))
    add('oldMedia', version=9, missing=old_missing + ['merchantProfiles'], **rich)
    add('candidate10', version=10, missing=[], present=['merchantProfiles', 'histories', 'reimbursement',
        'accounts', 'transfers', 'attachmentManifest', 'categoryIcons', 'categoryNames'] + old_missing,
        roundTripEqual=['customCategories', 'categoryOrder', 'categoryArchive', 'categoryNames', 'categoryIcons',
                        'monthlyBudgetCents', 'merchantProfiles', 'merchantChoices', 'forgottenThrough',
                        'confirmedAliases', 'resultPopup', 'records', 'histories', 'accounts', 'transfers',
                        'attachmentManifest', 'reimbursement'], selected='C', parameterCount=15,
        **dict(rich, merchantCount=1))
    failures = {
        'conflictingBill': ('records', '同一 UUID 对应不同内容'), 'future': ('version', '未知版本'),
        'badHash': ('images', 'ZIP CRC 正确，图片 SHA-256 不符'), 'missingOriginal': ('originals', '原件缺失'),
        'duplicateEntry': ('archive', '清单条目重名'), 'brokenAccount': ('records', '账单账户断链'),
        'brokenTransfer': ('transfers', '转入方缺失'), 'badSide': ('transfers', '负债方向错误'),
        'badRefund': ('records', '退款净额不平'), 'unknownCurrency': ('currency', '未知币种'),
        'foreignCurrency': ('currency', '非人民币'), 'badLength': ('attachmentManifest', '实际长度不符'),
        'overLimit': ('attachmentManifest', '声明图片长度超过 5 MiB'),
    }
    for source, (field, reason) in failures.items():
        status = 'UNSUPPORTED' if field in ('version', 'currency') else 'CORRUPT'
        add(source, blocked=True, field=field, issue=status, reason=reason)
    add('oldMedia', case='noSpace', inputs=dict(freeBytes=0), blocked=True, reason='暂存空间不足')
    return rows


def delta(uid, before, change, after):
    return dict(uid=uid, basis='DELTA', beforeCents=before, deltaCents=change, afterCents=after, confirmed=True)


def new_account(uid, after, basis='SNAPSHOT'):
    # 新建账户没有本地前值，单独断言期末，不将流水净额当作余额变化。
    return dict(uid=uid, basis=basis, beforeCents=None, afterCents=after, confirmed=True)


def plans():
    rows = []

    def add(key, source, target, decisions, **expected):
        rows.append(dict(id=key, source=source, target=target, decisions=decisions, expect=expected))

    for target in ['review', 'recycle', 'asset', 'transferOnly', 'protected', 'custom']:
        add('nonempty-' + target, 'v1', target, [], mode='MERGE', complete=False)
    add('missingSnapshot', 'v1', 'empty', [], complete=False, accountSnapshotAvailable=False)
    add('legacyPreserve', 'v9', 'protected', ['A:snapshot:80000'], mode='MERGE',
        keepMonthlyBudgetCents=180000, accounts=[new_account('A', 80000)])
    add('fullPending', 'adjusted', 'empty', [], canApply=False, needsConfirmation=['A'])
    add('full', 'adjusted', 'empty', ['A:snapshot:80000'], mode='EMPTY', canApply=True,
        insertedRecords=2, accounts=[new_account('A', 80000)])
    add('partialPending', 'adjusted', 'protected', ['expense:skip'], canApply=False,
        snapshotEligible=False, needsConfirmation=['A'])
    add('partialManual', 'adjusted', 'protected', ['expense:skip', 'A:manual:72000'], canApply=True,
        insertedRecords=1, accounts=[new_account('A', 72000, 'MANUAL')])
    add('partialSkip', 'adjusted', 'protected', ['A:skipGroup'], createdAccounts=0, insertedRecords=0,
        accounts=[dict(uid='A', basis='SKIP')])
    add('invalidate', 'adjusted', 'protected', ['expense:skip', 'A:manual:72000', 'expense:accept'],
        canApply=False, previousConfirmationValid=False, needsConfirmation=['A'])
    add('existing', 'v9', 'asset', ['A:delta:-3000'], canApply=True, insertedRecords=1,
        accounts=[delta('A', 50000, -3000, 47000)])
    add('existingUnconfirmed', 'v9', 'asset', [], canApply=False, needsConfirmation=['A'])
    add('debtExpense', 'liability', 'debt', ['B:delta:3000'], canApply=True,
        accounts=[delta('B', 20000, 3000, 23000)])
    add('overflow', 'v9', 'overflow', ['A:delta:-3000'], canApply=False, reason='低于 -99999999999 分')
    add('same', 'v9', 'same', [], autoSkip=['expense'], insertedRecords=0, unchangedCents={'A': 50000})
    add('sameWithinSource', 'duplicateBill', 'asset', ['A:delta:-3000'], insertedRecords=1,
        accounts=[delta('A', 50000, -3000, 47000)])
    for target, reason in [('changed', '同 ID 异内容'), ('similar', '异 ID 同交易'),
                           ('nameClash', '同名异账户'), ('recycle', '命中已删标记')]:
        add('unresolved-' + target, 'v9', target, [], canApply=False, reason=reason, autoSkip=[])
    add('preserveDeleted', 'v9', 'recycle', ['expense:keepDeleted', 'A:skipGroup'],
        insertedRecords=0, createdAccounts=0, deletedStillPresent=['expense'])
    add('mapAccount', 'v9', 'nameClash', ['A:map:otherAccount', 'otherAccount:delta:-3000'],
        canApply=True, createdAccounts=0, accounts=[delta('otherAccount', 50000, -3000, 47000)])
    add('keepLocal', 'v9', 'changed', ['expense:keepLocal'], insertedRecords=0,
        unchangedCents={'A': 50000}, retainedNote='本地已改')
    for target in ['category', 'preference']:
        add('conflict-' + target, 'candidate10', target, ['A:snapshot:80000', 'B:snapshot:12000'],
            canApply=False, unresolved=[target])
    add('forgotten', 'candidate10', 'forgotten', [], revivedChoices=0, learnedChoices=0,
        keepForgottenThrough=1700000040000)
    add('refundFresh', 'refund', 'asset', ['A:delta:-7000'], insertedRecords=1,
        accounts=[delta('A', 50000, -7000, 43000)])
    add('refundConflict', 'refund', 'originalPayment', [], canApply=False, unresolved=['refund'])
    add('refundBound', 'refund', 'originalPayment', ['refund:bindVerifiedOriginal', 'A:delta:3000'],
        insertedRecords=0, updatedRecords=1, accounts=[delta('A', 50000, 3000, 53000)])
    add('refundAgain', 'refund', 'refunded', [], insertedRecords=0, updatedRecords=0,
        unchangedCents={'A': 53000})
    add('bothSides', 'transfer', 'both', ['A:delta:-4000', 'B:delta:-4000'], canApply=True,
        insertedTransfers=1, accounts=[delta('A', 50000, -4000, 46000), delta('B', 20000, -4000, 16000)])
    add('oneSide', 'transfer', 'both', ['A:delta:-4000'], canApply=False, needsConfirmation=['B'])
    add('mixedSides', 'transfer', 'asset', ['A:delta:-4000', 'B:snapshot:12000'], canApply=True,
        insertedTransfers=1, accounts=[delta('A', 50000, -4000, 46000), new_account('B', 12000)])
    add('skipSide', 'transfer', 'protected', ['A:snapshot:80000', 'B:skipGroup'], canApply=False,
        insertedTransfers=0, previousConfirmationValid=False, needsConfirmation=['A'], snapshotEligible=False)
    add('skipBoth', 'transfer', 'both', ['transfer:skip'], insertedTransfers=0,
        unchangedCents={'A': 50000, 'B': 20000})
    add('fullRich', 'candidate10', 'empty', ['A:snapshot:80000', 'B:snapshot:12000'], canApply=True,
        insertedRecords=4, insertedTransfers=1, accounts=[new_account('A', 80000), new_account('B', 12000)])
    add('commitBase', 'candidate10', 'shared', ['original:reuseVerified', 'monthlyBudgetCents:accept',
        'resultPopup:accept', 'A:delta:49000', 'B:delta:-4000'], canApply=True, insertedRecords=4,
        insertedTransfers=1, accounts=[delta('A', 50000, 49000, 99000), delta('B', 20000, -4000, 16000)])
    return rows


def commits():
    rows = []

    def add(key, events, state, plan='commitBase', **expected):
        rows.append(dict(id=key, plan=plan, events=events, expect=dict(state=state, **expected)))

    for phase in ['afterRecordWrite', 'afterMediaPlacement', 'afterConfigSave', 'duringReconcile',
                  'afterReceiptBeforeCommit']:
        events = ['crash:' + phase, 'restart', 'restart']
        add(phase, events, 'before', success=False, receiptCount=0, checkAfterEachRestart=True)
        add(phase + '-retry', events + ['replan', 'confirm', 'apply'], 'after', receiptCount=1,
            restartStates=['before', 'before'], successfulApplications=1)
    for fault in ['swapExpenseAndRefundNetKeepingSum', 'assetPlusOneCent', 'missingTransferSide',
                  'refundTotalPlusOneCent', 'wrongMediaDigest', 'wrongConfigReadback']:
        add(fault, ['inject:' + fault, 'apply', 'restart', 'restart'], 'before', success=False,
            receiptCount=0, reportReasonRequired=True)
    for changed in ['sourceHash', 'targetRev', 'targetHash', 'decisionHash', 'freeBytes']:
        add('stale-' + changed, ['change:' + changed, 'apply'], 'atApplyEntry', success=False,
            targetWrites=0, receiptCount=0)
    replay = dict(extraRecords=0, extraTransfers=0, extraFiles=0, extraLinks=0,
                  extraDeltaCents={'A': 0, 'B': 0}, receiptCount=1, successfulApplications=1)
    for key, events in {
        'postCommit': ['crash:afterCommitBeforeReply', 'restart', 'restart', 'retrySamePlan'],
        'doubleClick': ['applyConcurrentlyTwice'],
        'retrySamePlan': ['apply', 'retrySamePlan'],
        'reselect': ['apply', 'reselectSameBytes', 'confirmIfNeeded', 'applyIfNeeded'],
        'rename': ['apply', 'reselectSameBytesAsAnotherName', 'confirmIfNeeded', 'applyIfNeeded'],
    }.items():
        add(key, events, 'after', originalReportRequired=key in ('postCommit', 'doubleClick', 'retrySamePlan'),
            **replay)
    add('existingReplay', ['apply', 'retrySamePlan'], 'existingAfter', plan='existing',
        extraRecords=0, extraDeltaCents={'A': 0}, extraFiles=0, originalReportRequired=True)
    add('unknownRecovery', ['crash:afterConfigSave', 'invalidateRecoverySnapshot', 'restart', 'attemptWrite'],
        'locked', success=False, subsequentWriteAllowed=False)
    return rows


def acceptance(image_bytes, original_bytes):
    return dict(
        readOnly=dict(targetWrites=0, onOpenCalls=0, sameTargetHash=True, learnedChoices=0),
        excluded=['credentials', 'permissions', 'authorizations', 'deletedRecords', 'recoveryDeadline'],
        inspect=inspections(image_bytes, original_bytes), plan=plans(), commit=commits(),
        reportFields='batchId mode missing inserted skipped conflicts accountDiffs recordTotals refunds transfers mediaChecks status reason'.split(),
        states={
            'before': dict(equalsTarget='shared', balances={'A': 50000, 'B': 20000}, records=1, transfers=0,
                           budgetCents=180000, selected='A', mediaFiles=1, originalLinks=['local'], imageRefs=0),
            'after': dict(balances={'A': 99000, 'B': 16000}, records=5, transfers=1, budgetCents=250000,
                          selected='C', mediaFiles=2, originalLinks=['local', 'expense'], imageRefs=2,
                          newFiles=1, originalDigestUnchanged=True, captureEnabled=False, learnedChoices=0,
                          batchTotalsFromInspect='candidate10',
                          targetTotals={'POSTED.INCOME': [1, 63000], 'POSTED.EXPENSE': [3, 13000],
                                        'REVIEW.EXPENSE': [1, 900]}),
            'existingAfter': dict(balances={'A': 47000}, records=1, transfers=0, mediaFiles=0),
            'atApplyEntry': dict(equalsStateAfterExternalChange=True),
            'locked': dict(recoveryUncertain=True, writesBlocked=True),
        },
    )
