from flask import Flask, request, jsonify, render_template
from flask_cors import CORS
from datetime import datetime
import uuid

app = Flask(__name__)
CORS(app)

tasks = {}       # 任务池
results = []     # 执行记录
cookies = {}     # device_id -> {dbcl2, ck, updated_at}

@app.route('/')
def index():
    return "Douban Task Backend Running. /admin 管理面板 | /api/config 拉任务"

@app.route('/admin')
def admin():
    return render_template('admin.html')

# ============ 任务管理 ============

@app.route('/api/task/create', methods=['POST'])
def create_task():
    d = request.get_json(silent=True) or {}
    tid = str(uuid.uuid4())[:8]
    task = {
        'task_id': tid,
        'topic_id': d.get('topic_id', '509833043'),
        'group_id': d.get('group_id', '760866'),
        'reason': d.get('reason', '引战'),
        'type': d.get('type', 'group_topic'),
        'created_at': datetime.now().isoformat(),
        'status': 'pending',
        'target_count': d.get('target_count', 300),
        'success_count': 0,
        'failed_count': 0
    }
    tasks[tid] = task
    print(f"[创建任务] {tid} {task['topic_id']} {task['reason']}")
    return jsonify({'code': 0, 'task_id': tid, 'config': task})

@app.route('/api/task/list')
def list_tasks():
    return jsonify({'total': len(tasks), 'tasks': list(tasks.values())})

@app.route('/api/task/<tid>')
def get_task(tid):
    t = tasks.get(tid)
    return jsonify({'code': 0, 'task': t}) if t else jsonify({'code': 1, 'msg': 'not found'})

# ============ 功能4：暂停 / 恢复 / 重置 ============

@app.route('/api/task/<tid>/pause', methods=['POST'])
def pause_task(tid):
    t = tasks.get(tid)
    if not t: return jsonify({'code': 1, 'msg': 'not found'})
    t['status'] = 'paused'
    return jsonify({'code': 0, 'msg': 'paused', 'task': t})

@app.route('/api/task/<tid>/resume', methods=['POST'])
def resume_task(tid):
    t = tasks.get(tid)
    if not t: return jsonify({'code': 1, 'msg': 'not found'})
    t['status'] = 'running'
    return jsonify({'code': 0, 'msg': 'resumed', 'task': t})

@app.route('/api/task/<tid>/reset', methods=['POST'])
def reset_task(tid):
    t = tasks.get(tid)
    if not t: return jsonify({'code': 1, 'msg': 'not found'})
    t['success_count'] = 0
    t['failed_count'] = 0
    t['status'] = 'pending'
    return jsonify({'code': 0, 'msg': 'reset', 'task': t})

# ============ 配置下发（App 启动时调） ============

@app.route('/api/config')
def get_config():
    # device_id 可选：用来做单设备限频
    device_id = request.args.get('device_id', '')
    pending = [t for t in tasks.values() if t['status'] in ('pending', 'running')]
    if not pending:
        return jsonify({'code': 1, 'msg': 'no pending/running task'})
    task = sorted(pending, key=lambda x: x['created_at'])[-1]
    if task['status'] == 'paused':
        return jsonify({'code': 2, 'msg': 'task is paused'})
    task['status'] = 'running'
    return jsonify({
        'code': 0,
        'task_id': task['task_id'],
        'topic_id': task['topic_id'],
        'group_id': task['group_id'],
        'reason': task['reason'],
        'type': task['type'],
        'target_count': task['target_count'],
        'success_count': task['success_count'],
        'device_id': device_id
    })

# ============ 功能5：Cookie 持久化 ============

@app.route('/api/cookie/save', methods=['POST'])
def cookie_save():
    d = request.get_json(silent=True) or {}
    sid = d.get('device_id') or request.remote_addr
    ck = d.get('ck', '')
    if not ck:
        return jsonify({'code': 1, 'msg': 'ck is empty'})
    cookies[sid] = {
        'dbcl2': d.get('dbcl2', ''),
        'ck': ck,
        'updated_at': datetime.now().isoformat()
    }
    print(f"[Cookie保存] {sid}")
    return jsonify({'code': 0, 'msg': 'saved'})

@app.route('/api/cookie/<sid>')
def cookie_get(sid):
    c = cookies.get(sid)
    return jsonify({'code': 0, 'cookie': c}) if c else jsonify({'code': 1, 'msg': 'not found'})

# ============ 结果上报（App 执行完调） ============

@app.route('/api/report/callback', methods=['POST'])
def callback():
    d = request.get_json(silent=True) or {}
    tid = d.get('task_id')
    rec = {
        'time': datetime.now().isoformat(),
        'task_id': tid,
        'device_id': d.get('device_id', ''),
        'ip': request.remote_addr,
        'ua': request.headers.get('User-Agent', ''),
        'status': d.get('status'),
        'reason': d.get('reason'),
        'type': d.get('type'),
        'retry': d.get('retry', 0),
        'msg': d.get('msg', ''),
        'response': d.get('response')
    }
    results.append(rec)
    if tid and tid in tasks:
        t = tasks[tid]
        if rec['status'] == 'OK': t['success_count'] += 1
        else: t['failed_count'] += 1
        if t['success_count'] + t['failed_count'] >= t['target_count']:
            t['status'] = 'completed'
    print(f"[上报] {tid} {rec['status']} retry={rec['retry']} {rec['msg']}")
    return jsonify({'code': 0, 'msg': 'received'})

# ============ 结果查看 ============

@app.route('/api/report/list')
def report_list():
    return jsonify({
        'total': len(results),
        'success': len([r for r in results if r['status'] == 'OK']),
        'failed': len([r for r in results if r['status'] != 'OK']),
        'list': results[-200:]
    })

@app.route('/api/report/stats')
def report_stats():
    by_task = {}
    for tid, t in tasks.items():
        by_task[tid] = {
            'topic': t['topic_id'], 'reason': t['reason'],
            'target': t['target_count'], 'success': t['success_count'],
            'failed': t['failed_count'], 'status': t['status']
        }
    return jsonify({'by_task': by_task, 'cookies': len(cookies)})

# server.py 底部
app = Flask(__name__)
# ...你的路由...

if __name__ == "__main__":
    app.run(host="0.0.0.0", port=int(__import__("os").environ.get("PORT", 8080)))