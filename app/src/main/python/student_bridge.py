import base64

import cv2
import numpy as np

from android_bridge import SHEET_TEMPLATES, dumps
from omr.local_warp import warp_with_mesh
from omr.perspective import warp_sheet
from omr.pipeline import process_exam_sheet


def _decision(decision, value_field):
    value = decision.get(value_field)
    raw = decision.get('selected')
    selected = raw if isinstance(raw, list) else [raw] if isinstance(raw, str) else []
    if decision.get('status') == 'ambiguous' and not selected:
        selected = [symbol for symbol, state in decision.get('bubble_states', {}).items() if state != 'blank']
    return {'status': decision.get('status', 'missing'),
            'value': value if isinstance(value, str) else None, 'selected': selected[:4]}


def _export_photo(frame):
    width = min(1280, frame.shape[1])
    height = round(frame.shape[0] * width / frame.shape[1])
    thumb = cv2.resize(frame, (width, height), interpolation=cv2.INTER_AREA)
    for quality in (86, 76, 64, 52):
        ok, jpeg = cv2.imencode('.jpg', thumb, [cv2.IMWRITE_JPEG_QUALITY, quality])
        if ok and jpeg.size <= 250_000:
            return base64.b64encode(jpeg.tobytes()).decode('ascii')
    return None


def recognize(path, template):
    frame = cv2.imread(path)
    if frame is None:
        return dumps({'error': 'Không đọc được ảnh. Hãy chụp lại.'})
    height, width = frame.shape[:2]
    if max(height, width) > 3500:
        scale = 3500 / max(height, width)
        frame = cv2.resize(frame, (round(width * scale), round(height * scale)), interpolation=cv2.INTER_AREA)
    result, _ = process_exam_sheet(frame, SHEET_TEMPLATES[template])
    if result.get('status') != 'ok':
        return dumps({'error': 'Chưa đọc được phiếu. Hãy chụp rõ, đủ bốn góc và dùng đúng mẫu phiếu.'})
    code = result.get('student', {}).get('ma_de', {})
    if code.get('status') != 'ok' or not code.get('value'):
        return dumps({'error': 'Chưa đọc rõ mã đề. Hãy chụp lại để thấy đủ vùng mã đề.'})

    alignment = result['alignment']
    width, height = (alignment['canonical_size'][axis] for axis in ('width', 'height'))
    mesh = alignment.get('local_mesh')
    if mesh:
        sheet = warp_with_mesh(frame, np.asarray(alignment['original_to_pre_refinement']), (width, height), mesh)
    else:
        sheet = warp_sheet(frame, np.asarray(alignment['original_to_canonical']), (width, height))
    photo = _export_photo(sheet)
    if not photo:
        return dumps({'error': 'Không chuẩn bị được ảnh phiếu. Hãy chụp lại.'})

    decisions = {f'P1:Q{question}': _decision(answer, 'answer') for question, answer in result['phan_1'].items()}
    decisions.update({f'P2:Q{question}:{field}': _decision(answer, 'answer')
                      for question, fields in result['phan_2'].items() for field, answer in fields.items()})
    for question, answer in result['phan_3'].items():
        decision = _decision(answer, 'value')
        columns = sorted(answer.get('columns', []), key=lambda column: column['column'])
        decision['selected'] = [column.get('symbol') or '' for column in columns]
        decisions[f'P3:Q{question}'] = decision
    points = {}
    for group, measurement in result['groups'].items():
        if group.startswith(('P1:', 'P2:', 'P3:')):
            points[group] = {symbol: [round(float(bubble['center_canonical'][0]) / width, 6),
                                      round(float(bubble['center_canonical'][1]) / height, 6),
                                      round(float(bubble['radius_px']) / width, 6)]
                             for symbol, bubble in measurement.get('bubble_scores', {}).items()}
    return dumps({'code': code['value'], 'decisions': decisions, 'points': points,
                  'photo': photo, 'aspect': round(height / width, 6)})
