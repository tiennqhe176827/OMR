import cv2
import numpy as np
from config import DEFAULT
from .roi_extraction import iter_groups, pixel_rect

COLORS = {'marker': (0, 255, 255), 'roi': (255, 255, 0), 'blank': (255, 0, 0),
          'ok': (0, 180, 0), 'multiple': (0, 0, 255), 'ambiguous': (0, 165, 255),
          'weak': (180, 0, 180)}
GRADE_WRONG = (0, 0, 230)
GRADE_CORRECTION = (187, 65, 127)


def draw_markers(image, markers, corners=None):
    canvas = image.copy()
    for marker in markers:
        cv2.polylines(canvas, [np.array(marker.polygon, np.int32)], True, COLORS['marker'], 2)
    if corners is not None:
        cv2.polylines(canvas, [np.asarray(corners, np.int32)], True, COLORS['ok'], 3)
        for i, point in enumerate(corners):
            cv2.putText(canvas, str(i), tuple(np.asarray(point, int)), cv2.FONT_HERSHEY_SIMPLEX, 1, COLORS['ok'], 2)
    return canvas


def draw_alignment(image, alignment):
    canvas = image.copy()
    for anchor in alignment['anchors']:
        expected, observed = (tuple(np.round(anchor[k]).astype(int)) for k in ('expected', 'observed'))
        cv2.circle(canvas, expected, 10, COLORS['marker'], 2)
        cv2.line(canvas, expected, observed, COLORS['multiple'], 2)
    error = alignment.get('error_px')
    label = f'{error:.2f}px' if error is not None else 'unavailable'
    color = COLORS['ok'] if alignment['status'] == 'ok' else COLORS['multiple']
    cv2.putText(canvas, f"alignment {alignment['status']} max={label}", (30, 40),
                cv2.FONT_HERSHEY_SIMPLEX, 0.8, color, 2)
    return canvas


def draw_template(image, template, decisions=None, labels=True):
    canvas = image.copy()
    height, width = canvas.shape[:2]
    for name, rect in template['regions'].items():
        r = pixel_rect(rect, (width, height))
        cv2.rectangle(canvas, (r.x, r.y), (r.x+r.w, r.y+r.h), COLORS['roi'], 2)
        cv2.putText(canvas, name, (r.x, r.y-4), cv2.FONT_HERSHEY_SIMPLEX, 0.6, COLORS['roi'], 1)
    for _, _, group in iter_groups(template):
        decision = decisions.get(group['id']) if decisions else None
        for bubble in group['bubbles']:
            center = (round(bubble['cx']*width), round(bubble['cy']*height))
            radius = round(bubble['radius']*min(width, height))
            state = 'blank'
            if decision:
                symbol = bubble['symbol']
                selected = decision['selected']
                is_selected = symbol in selected if isinstance(selected, list) else symbol == selected
                if is_selected:
                    state = decision['status']
                elif decision['bubble_states'][symbol] == 'weak':
                    state = 'weak'
                elif decision['status'] == 'ambiguous':
                    state = 'ambiguous'
            cv2.circle(canvas, center, radius, COLORS[state], DEFAULT.debug.line_width)
            if labels:
                cv2.putText(canvas, f"{group['id']}:{bubble['symbol']}", (center[0]+radius, center[1]),
                            cv2.FONT_HERSHEY_SIMPLEX, DEFAULT.debug.font_scale, COLORS[state], 1)
    return canvas


def draw_result(image, template, decisions, result):
    canvas = draw_template(image, template, decisions, labels=False)
    lines = [f"SBD = {result['student']['so_bao_danh']['value']}",
             f"Ma de = {result['student']['ma_de']['value']}"]
    for region, _, group in iter_groups(template):
        if region in ('phan_1', 'phan_2'):
            b = group['bubbles'][0]
            decision = decisions[group['id']]
            text = f"{group['id']}={decision['selected'] or decision['status']}"
            cv2.putText(canvas, text, (round(b['cx']*canvas.shape[1]), round(b['cy']*canvas.shape[0])-12),
                        cv2.FONT_HERSHEY_SIMPLEX, DEFAULT.debug.font_scale, COLORS.get(decision['status'], COLORS['ambiguous']), 1)
    lines.extend(f"P3:Q{q} = {v['value']} ({v['status']})" for q, v in result['phan_3'].items())
    for i, text in enumerate(lines):
        cv2.putText(canvas, text, (30, 35+i*25), cv2.FONT_HERSHEY_SIMPLEX, 0.65, (0, 100, 0), 2)
    return canvas


def draw_grid(image, template, decisions=None):
    """Diagnostic cells around configured bubbles; scoring stays inside circles."""
    canvas = image.copy()
    tint = image.copy()
    height, width = image.shape[:2]
    cells = []
    for region in ('sbd', 'ma_de', 'phan_1', 'phan_2', 'phan_3'):
        for block in template[region]['blocks']:
            bubbles = [b for group in block['groups'] for b in group['bubbles']]
            radius = float(np.median([b['radius']*min(width, height) for b in bubbles]))
            def spacing(axis, extent):
                values = sorted(b[axis]*extent for b in bubbles)
                clusters = [[values[0]]]
                for value in values[1:]:
                    if value-clusters[-1][-1] > radius:
                        clusters.append([value])
                    else:
                        clusters[-1].append(value)
                centers = [np.mean(c) for c in clusters]
                return float(np.median(np.diff(centers))) if len(centers) > 1 else radius*3
            dx, dy = spacing('cx', width), spacing('cy', height)
            for group in block['groups']:
                decision = decisions.get(group['id']) if decisions else None
                for b in group['bubbles']:
                    x, y = b['cx']*width, b['cy']*height
                    lo, hi = (round(x-dx/2), round(y-dy/2)), (round(x+dx/2), round(y+dy/2))
                    color, selected = (160, 150, 130), False
                    if decision:
                        value = decision['selected']
                        selected = b['symbol'] in value if isinstance(value, list) else value == b['symbol']
                        if selected:
                            color = COLORS[decision['status']]
                        elif decision['status'] == 'ambiguous' and decision['bubble_states'][b['symbol']] != 'blank':
                            color = COLORS['ambiguous']
                    if selected:
                        cv2.rectangle(tint, lo, hi, color, -1)
                    cells.append((lo, hi, (round(x), round(y)), color, selected, b['radius']*min(width, height)))
    canvas = cv2.addWeighted(tint, .28, canvas, .72, 0)
    for lo, hi, center, color, selected, radius in cells:
        cv2.rectangle(canvas, lo, hi, color, 2 if selected else 1)
        if selected:
            cv2.circle(canvas, center, max(2, round(radius*.65)), color, 2)
    return canvas


def answer_needs_review(decision):
    return decision.get('source') != 'manual' and decision.get('status', 'missing') not in ('ok', 'blank')


def short_answer_columns(all_groups, question):
    prefix = f'P3:Q{question}:C'
    return [group for _, group in sorted(
        (int(group_id[len(prefix):]), group) for group_id, group in all_groups.items()
        if group_id.startswith(prefix) and group_id[len(prefix):].isdigit()
    )]


def short_answer_symbols(value, groups):
    from .grading import numeric
    exact = value.strip().lstrip('+').replace('.', ',')
    number = format(numeric(value), 'f')
    compact = (number.rstrip('0').rstrip('.') if '.' in number else number).replace('.', ',')
    for symbols in (exact, compact):
        for offset in range(len(groups) - len(symbols) + 1):
            if all(symbol in group.get('bubble_scores', {})
                   for symbol, group in zip(symbols, groups[offset:])):
                return [None]*offset + list(symbols) + [None]*(len(groups)-offset-len(symbols))
    return None


def _draw_graded_entry(canvas, decision, comparison, groups, short=False):
    review = answer_needs_review(decision) or (
        comparison is not None and comparison.get('correct_min') != comparison.get('correct_max'))
    correct = not review and comparison is not None and comparison['correct_min'] == 1
    wrong = not review and comparison is not None and not correct
    if review:
        selected_color = COLORS['ambiguous']
    elif comparison is None:
        selected_color = (150, 150, 150)
    else:
        selected_color = COLORS['ok'] if correct else GRADE_WRONG
    expected = comparison.get('expected') if wrong else None
    solutions = short_answer_symbols(expected, groups) if short and expected else [expected]*len(groups)

    def mark(bubbles, symbol, color, fill=False):
        bubble = bubbles.get(symbol)
        if not bubble or 'center_canonical' not in bubble:
            return
        center = tuple(round(x) for x in bubble['center_canonical'])
        radius = bubble['radius_px']
        cv2.circle(canvas, center, max(3, round(radius*(.66 if fill else 1.14))), color,
                   -1 if fill else max(3, round(radius*.35)))

    for index, group in enumerate(groups):
        bubbles = group.get('bubble_scores', {})
        selected = group.get('selected') if short else decision.get('answer')
        if selected is None and not short:
            selected = decision.get('selected', decision.get('original_recognition', {}).get('selected'))
        if selected is None and review:
            selected = [symbol for symbol, state in group.get('bubble_states', {}).items() if state != 'blank']
        solution = solutions[index] if solutions is not None else None
        if not isinstance(selected, list):
            selected = [selected]
        for symbol in selected:
            if symbol is not None and symbol != solution:
                mark(bubbles, symbol, selected_color)
        if solution is not None:
            mark(bubbles, solution, GRADE_CORRECTION, fill=True)

    if short and expected and solutions is None:
        bubbles = [bubble for group in groups for bubble in group.get('bubble_scores', {}).values()
                   if 'center_canonical' in bubble]
        if bubbles:
            left = min(b['center_canonical'][0] for b in bubbles)
            bottom = max(b['center_canonical'][1] + 2*b['radius_px'] for b in bubbles)
            cv2.putText(canvas, expected.replace('.', ','), (round(left), min(canvas.shape[0]-4, round(bottom))),
                        cv2.FONT_HERSHEY_SIMPLEX, .65, GRADE_CORRECTION, 2, cv2.LINE_AA)


def _correct_counts(details):
    sections, true_false = {}, []
    for detail in details:
        section = detail['section']
        comparisons = detail['statements'].values() if section == 'phan_2' else (detail,)
        low = sum(item['correct_min'] for item in comparisons)
        high = sum(item['correct_max'] for item in comparisons)
        size = len(comparisons)
        prior_low, prior_high, prior_size = sections.get(section, (0, 0, 0))
        sections[section] = (prior_low+low, prior_high+high, prior_size+size)
        if section == 'phan_2':
            true_false.append((detail['question'], (low, high, size)))
    return sections, true_false


def _add_score_header(canvas, result):
    width = canvas.shape[1]
    font = cv2.FONT_HERSHEY_SIMPLEX
    background, text, accent = (250, 251, 252), (38, 43, 53), (120, 47, 89)
    grading = result.get('grading', {})
    counts, true_false = _correct_counts(grading.get('details', []))
    header_height = .204 if true_false else .168
    header = np.full((max(1, round(width*header_height)), width, 3), background, dtype=canvas.dtype)

    def put(label, x, y, scale, limit, color=text, center=False):
        scale *= width/1600
        thickness = max(1, round(3*scale))
        text_width = cv2.getTextSize(label, font, scale, thickness)[0][0]
        if text_width > limit:
            scale *= limit/text_width
            thickness = max(1, round(3*scale))
            text_width = cv2.getTextSize(label, font, scale, thickness)[0][0]
        if center:
            x -= text_width/2
        cv2.putText(header, label, (round(x), round(width*y)), font, scale, color, thickness, cv2.LINE_AA)

    def format_number(value):
        return f'{value:.2f}'.rstrip('0').rstrip('.').replace('.', ',')

    def score_text(score):
        if 'score_min' not in score:
            return '--'
        low, high = format_number(score['score_min']), format_number(score['score_max'])
        earned = low if low == high else f'{low}-{high}'
        return f'{earned} / {format_number(score["maximum"])}'

    def count_text(count):
        low, high, total = count
        correct = str(low) if low == high else f'{low}-{high}'
        return f'{correct}/{total}'

    student = result.get('student', {})
    identity = '   '.join(
        f'{label}: {student.get(field, {}).get("value") or "--"}'
        for label, field in (('SBD', 'so_bao_danh'), ('MA DE', 'ma_de'))
    )
    put(identity, .023*width, .032, 1.4, .39*width)
    legend_x = .45*width
    for label, color, span in (
        ('Dung', COLORS['ok'], .11), ('Sai', GRADE_WRONG, .09),
        ('Dap an dung', GRADE_CORRECTION, .176), ('Chua ro', COLORS['ambiguous'], .15),
    ):
        cv2.circle(header, (round(legend_x), round(width*.025)), max(1, round(width*.0048)),
                   color, -1, cv2.LINE_AA)
        put(label, legend_x + .012*width, .032, 1.18, (span-.022)*width)
        legend_x += span*width

    left, right = round(.018*width), round(.982*width)
    top, bottom = round(.046*width), round(.158*width)
    cell_width = (right-left)/4
    border = (221, 216, 222)
    stroke = max(1, round(width*.0018))
    cv2.rectangle(header, (left, top), (right, bottom), (247, 244, 243), -1)
    cv2.rectangle(header, (round(left+3*cell_width), top), (right, bottom), (248, 233, 243), -1)
    cv2.rectangle(header, (left, top), (right, bottom), border, stroke)
    for index in range(1, 4):
        boundary = round(left + index*cell_width)
        cv2.line(header, (boundary, top), (boundary, bottom), border, stroke)

    total = 'TONG TAM' if grading.get('status') == 'review_required' else 'TONG DIEM'
    sections = grading.get('sections', {})
    columns = (('PHAN I', 'phan_1'), ('PHAN II', 'phan_2'), ('PHAN III', 'phan_3'), (total, None))
    for index, (label, section) in enumerate(columns):
        x = left + (index+.5)*cell_width
        score = grading if section is None else sections.get(section, {})
        color = accent if section is None else text
        put(label, x, .077, 1.6, .86*cell_width, color, center=True)
        count = counts.get(section)
        score_baseline, score_scale = (.116, 1.96) if count else (.128, 2.22)
        put(score_text(score), x, score_baseline, score_scale, .86*cell_width, color, center=True)
        if count:
            unit = 'Y' if section == 'phan_2' else 'CAU'
            put(f'DUNG {count_text(count)} {unit}', x, .144, 1.31, .86*cell_width, text, center=True)

    if true_false:
        row_top, row_bottom = round(.165*width), round(.195*width)
        cv2.rectangle(header, (left, row_top), (right, row_bottom), (247, 244, 243), -1)
        cv2.rectangle(header, (left, row_top), (right, row_bottom), border, stroke)
        put('PHAN II', left+.062*width, .186, 1.28, .102*width, text, center=True)
        start = left+.125*width
        question_width = (right-start)/len(true_false)
        for index, (question, count) in enumerate(true_false):
            boundary = start + index*question_width
            cv2.line(header, (round(boundary), row_top), (round(boundary), row_bottom), border, stroke)
            put(f'CAU {question}  {count_text(count)}', boundary+question_width/2, .186, 1.34,
                .9*question_width, text, center=True)
    return cv2.vconcat([header, canvas])


def draw_graded_answers(image, result, *, include_summary=True):
    """Show the score and distinguish verified errors from undecided answers."""
    canvas = cv2.cvtColor(image, cv2.COLOR_GRAY2BGR) if image.ndim == 2 else image.copy()
    details = {(d['section'], str(d['question'])): d
               for d in result.get('grading', {}).get('details', [])}
    groups = result.get('groups', {})
    for section, prefix in (('phan_1', 'P1'), ('phan_2', 'P2'), ('phan_3', 'P3')):
        for question, answer in result.get(section, {}).items():
            detail = details.get((section, question))
            if details and detail is None:
                continue
            if section == 'phan_3':
                _draw_graded_entry(canvas, answer, detail, short_answer_columns(groups, question), short=True)
            elif section == 'phan_2':
                for item, decision in answer.items():
                    group = groups.get(f'{prefix}:Q{question}:{item}', {})
                    comparison = detail.get('statements', {}).get(item) if detail else None
                    _draw_graded_entry(canvas, decision, comparison, [group])
            else:
                group = groups.get(f'{prefix}:Q{question}', {})
                _draw_graded_entry(canvas, answer, detail, [group])
    return _add_score_header(canvas, result) if include_summary else canvas
