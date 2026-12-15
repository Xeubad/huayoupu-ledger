"""生成账本迁移 JVM 测试的合成夹具。仅使用 Python 3.9+ 标准库。"""

import argparse
from copy import deepcopy
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import struct
from uuid import UUID
import warnings
from zipfile import ZipFile, ZipInfo
import zlib

from expectations import acceptance


DEFAULT_OUTPUT = Path(__file__).resolve().parents[2] / 'app/src/test/resources/migration-fixtures'
AT = 1_700_000_000_000
IDS = {name: str(UUID(int=n)) for n, name in enumerate((
    'A', 'B', 'otherAccount', 'income', 'expense', 'refund', 'review',
    'transfer', 'local', 'similar', 'original', 'otherTransfer', 'missing',
), start=1)}


def encoded(value):
    return (json.dumps(value, sort_keys=True, indent=2, ensure_ascii=False) + '\n').encode()


def digest(content):
    return sha256(content).hexdigest()


def png(rgb):
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data))

    header = struct.pack('>IIBBBBB', 2, 2, 8, 2, 0, 0, 0)
    rows = (b'\0' + bytes(rgb) * 2) * 2
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header)
            + chunk(b'IDAT', zlib.compress(rows, 0)) + chunk(b'IEND', b''))


SCREEN = png((7, 88, 123))
ORIGINAL = png((201, 111, 21))
IMAGE_PATH = 'images/' + digest(SCREEN) + '.bin'
ORIGINAL_PATH = 'originals/' + digest(ORIGINAL) + '.bin'
MEDIA = {IMAGE_PATH: SCREEN, ORIGINAL_PATH: ORIGINAL}


def account(key, cents):
    return dict(uid=IDS[key], name='合成负债' if key == 'B' else '合成资产',
                description='', kind='custom', amountCents=cents, includedInAssets=True,
                type='LIABILITY' if key == 'B' else 'ASSET')


def bill(key, amount, effect, direction='EXPENSE', state='POSTED', owner='A'):
    at = AT + UUID(IDS[key]).int * 1000
    return dict(uid=IDS[key], source='MANUAL', origin='synthetic', text='', receivedAt=at,
                amount=amount, direction=direction, merchant='合成甲', occurredAt=at,
                category='餐饮' if direction == 'EXPENSE' else '其他收益',
                transactionId='synthetic-' + key, reliable=True, timeExplicit=True,
                state=state, reason='', note='', tags=[], requiresReimbursement=False,
                identities=[], accountUid=IDS[owner] if owner else None, accountEffect=effect)


INCOME = bill('income', 63000, 63000, 'INCOME')
EXPENSE = bill('expense', 3000, -3000)
REVIEW = bill('review', 900, 0, state='REVIEW', owner=None)
PAYMENT = bill('refund', 10000, -10000)
REFUND = dict(PAYMENT, amount=7000, accountEffect=-7000,
              refund=dict(provider='wechat', originalAmountCents=10000, refundedCents=3000,
                          mode='cumulative', refundId=None))
TRANSFER = dict(uid=IDS['transfer'], fromUid=IDS['A'], toUid=IDS['B'], amountCents=4000,
                occurredAt=AT + 20000, note='', fromEffect=-4000, toEffect=-4000)
ASSET = account('A', 80000)
DEBT = account('B', 12000)
PROFILE = dict(key='合成甲', direction='EXPENSE', name='合成甲', category='餐饮',
               tags=[], note='', source='user', updatedAt=AT + 30000)


def ledger(records, accounts=(ASSET,), transfers=(), version=9):
    data = dict(format='simple-ledger', version=version, records=deepcopy(list(records)),
                channels=dict(ocr=False, sms=False, page=False, notification=False))
    if version >= 2:
        data['accounts'] = deepcopy(list(accounts))
        data['customCategories'] = dict(expense=[], income=[])
        if version < 8:
            for item in data['accounts']:
                item.pop('includedInAssets')
    if version >= 6:
        data['defaultAccountUid'] = None
    if version >= 7:
        data['channelDefaultAccounts'] = {}
    if version >= 8:
        data['transfers'] = deepcopy(list(transfers))
    for row in data['records']:
        if version < 6:
            row.pop('accountUid')
            row.pop('accountEffect')
        if version < 5:
            row.pop('requiresReimbursement')
        if version < 4:
            row.pop('tags')
    return data


def reimbursement(key=None):
    data = dict(version=1, expenses=[], claims=[], items=[], attachments=[], links=[], repayments=[])
    if key:
        data['expenses'].append(dict(recordUid=IDS[key], requestedCents=3000, purpose='合成',
                                     differenceReason='', unitRequirements='', materialsReviewed=False))
        data['attachments'].append(dict(uid=IDS['original'], name='synthetic.png', mime='image/png',
                                        kind='payment', sha256=digest(ORIGINAL), size=len(ORIGINAL),
                                        invoiceNumber='', issueDate='', buyer='', taxId='',
                                        amountCents=3000, reviewed=False))
        data['links'].append(dict(attachmentUid=IDS['original'], recordUid=IDS[key]))
    return data


def history(sequence, kind, amount, refunded, asset=None):
    return dict(sequence=sequence, at=AT + 10000 + sequence, kind=kind, amountCents=amount,
                refundedCents=refunded, rawText='合成', refundMode='cumulative', refundId=None,
                refundAmountCents=refunded or None, image=None, asset=asset)


def rich_v9():
    data = ledger([INCOME, dict(EXPENSE, requiresReimbursement=True), REFUND, REVIEW],
                  [ASSET, DEBT], [TRANSFER])
    data['histories'] = {
        IDS['expense']: [history(1, 'payment', 3000, 0, digest(SCREEN))],
        IDS['refund']: [history(1, 'payment', 10000, 0),
                        history(2, 'partial_refund', 7000, 3000, digest(SCREEN))],
    }
    data['reimbursement'] = reimbursement('expense')
    return data


def candidate_v10():
    # 仅此处假设 v10 字段布局。现有 v9 读取器尚不接收该版本。
    data = rich_v9()
    data.update(version=10, currency='CNY', merchantProfiles=[PROFILE], monthlyBudgetCents=250000)
    data['customCategories']['expense'] = [dict(name='合成组', parent=None),
                                          dict(name='子甲', parent='合成组'), dict(name='子乙', parent='合成组')]
    data['categoryOrder'] = [dict(direction='EXPENSE', parent=None, names=['合成组', '交通', '餐饮']),
                             dict(direction='EXPENSE', parent='合成组', names=['子乙', '子甲'])]
    data['categoryArchive'] = [dict(direction='EXPENSE', path=path, selfArchived=flag)
                               for path, flag in [('合成组', True), ('合成组/子甲', False), ('合成组/子乙', True)]]
    data['categoryNames'] = [dict(direction='EXPENSE', path='餐饮', name='合成餐费')]
    data['categoryIcons'] = [dict(direction='EXPENSE', path='餐饮', icon='mug-hot')]
    data['merchantChoices'] = [dict(key='合成甲', direction='EXPENSE', path='餐饮', source='user',
                                    recordUid=IDS['expense'], at=AT + 30000)]
    data['forgottenThrough'] = [dict(key='合成乙', direction='EXPENSE', at=AT + 20000)]
    data['confirmedAliases'] = [dict(alias='合成甲分店', brand='合成甲', confirmed=True)]
    data['resultPopup'] = dict(selected='C',
                               A=dict(size='SMALL', widthPercent=61, textSp=14, radiusDp=9, durationSeconds=3),
                               B=dict(size='STANDARD', widthPercent=77, textSp=17, radiusDp=21, durationSeconds=8),
                               C=dict(size='LARGE', widthPercent=99, textSp=22, radiusDp=31, durationSeconds=15))
    data['attachmentManifest'] = [dict(path=path, length=len(blob), sha256=digest(blob))
                                  for path, blob in MEDIA.items()]
    data['sections'] = sorted(data.keys() - {'format', 'version', 'currency'})
    return data


def archive(data, media=None, duplicate=False):
    manifest = dict(format='simple-ledger-archive', version=1, ledger=data, merchantIcons={})
    # 保留字段插入顺序，让 duplicateBill 的第二笔具备不同的原始键序。
    content = json.dumps(manifest, ensure_ascii=False, separators=(',', ':')).encode()
    entries = [('manifest.json', content), *sorted((media or {}).items())]
    if duplicate:
        entries.append(entries[0])
    buffer = BytesIO()
    with ZipFile(buffer, 'w') as stream, warnings.catch_warnings():
        if duplicate:
            warnings.filterwarnings('ignore', message="Duplicate name: 'manifest.json'", category=UserWarning)
        for path, content in entries:
            info = ZipInfo(path, (2026, 12, 14, 0, 0, 0))
            info.create_system = 3
            stream.writestr(info, content)
    return buffer.getvalue()


def sources():
    bundles = {f'v{version}': archive(ledger([EXPENSE], version=version)) for version in range(1, 10)}
    adjusted = ledger([INCOME, EXPENSE])
    rich = rich_v9()
    candidate = candidate_v10()
    bundles.update(
        explicitEmpty=archive(dict(ledger([EXPENSE]), merchantProfiles=[], histories={}, reimbursement=reimbursement())),
        oldMedia=archive(rich, MEDIA), candidate10=archive(candidate, MEDIA),
        adjusted=archive(adjusted), refund=archive(ledger([REFUND])),
        transfer=archive(ledger([], [ASSET, DEBT], [TRANSFER])),
        liability=archive(ledger([bill('expense', 3000, 3000, owner='B')], [DEBT])),
        duplicateBill=archive(ledger([EXPENSE, dict(reversed(list(EXPENSE.items())))])),
        conflictingBill=archive(ledger([EXPENSE, dict(EXPENSE, note='仅备注不同')])),
        future=archive(dict(adjusted, version=999)),
        badHash=archive(rich, {IMAGE_PATH: ORIGINAL, ORIGINAL_PATH: ORIGINAL}),
        missingOriginal=archive(rich, {IMAGE_PATH: SCREEN}),
        duplicateEntry=archive(adjusted, duplicate=True),
        brokenAccount=archive(ledger([dict(EXPENSE, accountUid=IDS['missing'])])),
        brokenTransfer=archive(ledger([], [ASSET], [TRANSFER])),
        badSide=archive(ledger([], [ASSET, DEBT], [dict(TRANSFER, toEffect=4000)])),
        badRefund=archive(ledger([dict(REFUND, amount=7100, accountEffect=-7100)])),
        unknownCurrency=archive(dict(candidate, currency='ZZZ'), MEDIA),
        foreignCurrency=archive(dict(candidate, currency='USD'), MEDIA),
    )
    for key, length in [('badLength', len(SCREEN) + 1), ('overLimit', 5 * 1024 * 1024 + 1)]:
        changed = deepcopy(candidate)
        changed['attachmentManifest'][0]['length'] = length
        bundles[key] = archive(changed, MEDIA)
    return bundles


def targets():
    a = account('A', 50000)
    b = account('B', 20000)
    previous = dict(bill('local', 3000, -3000), requiresReimbursement=True, merchant='合成本地')
    previous_popup = dict(selected='A',
                          A=dict(size='STANDARD', widthPercent=70, textSp=16, radiusDp=32, durationSeconds=6),
                          B=dict(size='STANDARD', widthPercent=85, textSp=16, radiusDp=20, durationSeconds=6),
                          C=dict(size='STANDARD', widthPercent=95, textSp=16, radiusDp=16, durationSeconds=6))
    return {
        'empty': {}, 'asset': dict(accounts=[a]), 'debt': dict(accounts=[b]), 'both': dict(accounts=[a, b]),
        'protected': dict(monthlyBudgetCents=180000), 'review': dict(records=[REVIEW]),
        'recycle': dict(deletedRecords=[dict(EXPENSE, accountUid=None, accountEffect=0)]),
        'custom': dict(customCategories=dict(expense=[dict(name='本地组', parent=None)], income=[])),
        'transferOnly': dict(accounts=[a, b], transfers=[dict(TRANSFER, uid=IDS['otherTransfer'], amountCents=500,
                                                         fromEffect=-500, toEffect=-500)]),
        'same': dict(accounts=[a], records=[EXPENSE]),
        'changed': dict(accounts=[a], records=[dict(EXPENSE, note='本地已改')]),
        'similar': dict(accounts=[a], records=[dict(EXPENSE, uid=IDS['similar'])]),
        'nameClash': dict(accounts=[account('otherAccount', 50000)]),
        'originalPayment': dict(accounts=[a], records=[PAYMENT]),
        'refunded': dict(accounts=[account('A', 53000)], records=[REFUND]),
        'overflow': dict(accounts=[account('A', -99999999999)]),
        'preference': dict(merchantChoices=[dict(key='合成甲', direction='EXPENSE', path='交通',
                                               source='user', at=AT + 31000)]),
        'forgotten': dict(forgottenThrough=[dict(key='合成甲', direction='EXPENSE', at=AT + 40000)]),
        'category': dict(categoryNames=[dict(direction='EXPENSE', path='餐饮', name='本地餐费')]),
        'shared': dict(accounts=[a, b], records=[previous], reimbursement=reimbursement('local'),
                       mediaPaths=[ORIGINAL_PATH], monthlyBudgetCents=180000, resultPopup=previous_popup),
    }


def check_inputs(bundles, cases, snapshots):
    # 检查样本本身及用例引用。余额和故障结论在 expectations.py 中独立列举。
    decoded = {}
    for name, blob in bundles.items():
        with ZipFile(BytesIO(blob)) as stream:
            assert stream.testzip() is None, name
            paths = stream.namelist()
            assert (len(paths) != len(set(paths))) == (name == 'duplicateEntry'), name
            decoded[name] = json.loads(stream.read('manifest.json'))['ledger']
            bad = [path for path in paths if path != 'manifest.json' and digest(stream.read(path)) != Path(path).stem]
            assert bad == ([IMAGE_PATH] if name == 'badHash' else []), name
            if 'reimbursement' in decoded[name]:
                originals = decoded[name]['reimbursement']['attachments']
                missing = [item for item in originals if 'originals/' + item['sha256'] + '.bin' not in paths]
                assert len(missing) == int(name == 'missingOriginal'), name
    assert 'merchantProfiles' not in decoded['v9'] and decoded['explicitEmpty']['merchantProfiles'] == []
    assert decoded['duplicateBill']['records'] == [EXPENSE, EXPENSE]
    first, second = decoded['duplicateBill']['records']
    assert list(first) == list(reversed(second))
    assert decoded['conflictingBill']['records'][1] != EXPENSE
    assert sum(row['accountEffect'] for row in decoded['adjusted']['records']) == 60000
    assert decoded['adjusted']['accounts'][0]['amountCents'] == 80000
    full = decoded['candidate10']
    assert [row['accountEffect'] for row in full['records']] == [63000, -3000, -7000, 0]
    assert [len(full['resultPopup'][key]) for key in 'ABC'] == [5, 5, 5]
    assert full['reimbursement']['attachments'] == snapshots['shared']['reimbursement']['attachments']
    assert decoded['badLength']['attachmentManifest'][0]['length'] == len(SCREEN) + 1
    assert decoded['overLimit']['attachmentManifest'][0]['length'] > 5 * 1024 * 1024
    assert [row['asset'] for history_list in full['histories'].values() for row in history_list
            if row['asset']] == [digest(SCREEN), digest(SCREEN)]
    for item in full['attachmentManifest']:
        blob = MEDIA[item['path']]
        assert item['length'] == len(blob) and item['sha256'] == digest(blob)
    assert set(bundles) == {case['source'] for case in cases['inspect']}
    assert set(snapshots) == {case['target'] for case in cases['plan']}
    for group in ('inspect', 'plan', 'commit'):
        rows = cases[group]
        assert len({row['id'] for row in rows}) == len(rows)
    plans = {row['id']: row for row in cases['plan']}
    for row in cases['commit']:
        assert plans[row['plan']]['expect']['canApply']
        assert row['expect']['state'] in cases['states']
    assert cases['states']['after']['balances'] == {
        diff['uid']: diff['afterCents'] for diff in plans['commitBase']['expect']['accounts']
    }
    for row in cases['plan']:
        assert row['source'] in bundles
        for diff in row['expect'].get('accounts', []):
            if diff['basis'] == 'DELTA':
                accounts = snapshots[row['target']]['accounts']
                assert any(a['uid'] == IDS[diff['uid']] and a['amountCents'] == diff['beforeCents'] for a in accounts)
                assert diff['beforeCents'] + diff['deltaCents'] == diff['afterCents'], row['id']


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--output', type=Path, default=DEFAULT_OUTPUT, help='夹具目录，默认为 app/src/test/resources/migration-fixtures')
    cli.add_argument('--check', action='store_true', help='仅在内存重建并逐字节复核已生成的输入')
    args = cli.parse_args()
    if not __debug__:
        cli.error('请启用 Python 断言')
    bundles = sources()
    snapshots = targets()
    cases = acceptance(len(SCREEN), len(ORIGINAL))
    check_inputs(bundles, cases, snapshots)
    outputs = {f'zip/{key}.zip': content for key, content in bundles.items()}
    outputs['targets.json'] = encoded(dict(ids=IDS, targets=snapshots))
    outputs['acceptance.json'] = encoded(cases)
    outputs['sha256.json'] = encoded({name: digest(content) for name, content in outputs.items()})
    destination = args.output.resolve()
    for name, content in outputs.items():
        path = destination / name
        if path.resolve() != path:
            raise ValueError(f'输出路径包含符号链接 {name}')
        if args.check:
            if not path.is_file() or path.read_bytes() != content:
                raise SystemExit(f'样本缺失或不一致 {name}')
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
    print('复核通过' if args.check else '生成完成', len(bundles), 'ZIP，', len(snapshots), '目标，',
          {key: len(cases[key]) for key in ('inspect', 'plan', 'commit')})


if __name__ == '__main__':
    main()
