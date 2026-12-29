'use strict';
const vscode = require('vscode');
const path = require('node:path');
const fs = require('node:fs/promises');
const { execFile } = require('node:child_process');
const run = require('node:util').promisify(execFile);
const members = require('./members.json');

function activate(context) {
    const { workspace, window, languages, commands } = vscode;
    const diagnostics = languages.createDiagnosticCollection('Virel');
    const log = window.createOutputChannel('Virel');
    const pending = new Map();
    const supported = doc => doc?.languageId === 'virel' && doc.uri.scheme === 'file';
    const reset = doc => {
        pending.delete(doc);
        diagnostics.delete(doc.uri);
    };

    async function check(doc, build, automatic = false) {
        if (!supported(doc) || !workspace.isTrusted) return;
        const settings = workspace.getConfiguration('virel', doc.uri);
        if (automatic && !settings.get('checkOnSave', true)) return;
        if (doc.isDirty && !(await doc.save())) return;
        const token = Symbol();
        pending.set(doc, token);
        const current = () => pending.get(doc) === token && !doc.isDirty && !doc.isClosed;
        const file = doc.uri.fsPath;
        const compiler = settings.get('compilerPath', 'virelc');
        const cwd = workspace.getWorkspaceFolder(doc.uri)?.uri.fsPath || path.dirname(file);
        let output;
        try {
            let args = ['--parse', file];
            if (build) {
                const root = path.join(cwd, 'build');
                await fs.mkdir(root, { recursive: true });
                const dir = await fs.mkdtemp(path.join(root, 'virel-'));
                output = path.join(dir, path.basename(file) + '.elf');
                args = ['--target', 'arm64-virt-runtime', file, '-o', output,
                    '--opt-level', String(settings.get('optimization', 2))];
            }
            const result = await run(compiler, args, {cwd, timeout: 120000, shell: false});
            if (!current()) return;
            diagnostics.delete(doc.uri);
            if (!automatic) {
                log.appendLine(result.stdout.trim());
                if (output) log.show(true);
                window.showInformationMessage(output ? 'Virel ELF: ' + output : 'Virel: Syntax OK');
            }
        } catch (err) {
            if (!current()) return;
            const message = err.code === 'ENOENT' ? 'Set virel.compilerPath to the full path of virelc.'
                : (err.stderr || err.message).trim();
            log.appendLine(message);
            const items = [];
            for (const line of message.split(/\r?\n/)) {
                const m = /^(.+?):(\d+):(\d+):\s*(.+)$/.exec(line);
                if (!m || ![file, path.basename(file)].includes(m[1])) continue;
                const pos = doc.validatePosition(new vscode.Position(Math.max(0,+m[2]-1), Math.max(0,+m[3]-1)));
                const range = doc.getWordRangeAtPosition(pos) || new vscode.Range(pos, pos.translate(0,1));
                const item = new vscode.Diagnostic(range, m[4], vscode.DiagnosticSeverity.Error);
                item.source = 'virelc';
                items.push(item);
            }
            diagnostics.set(doc.uri, items);
            if (!automatic || !items.length) {
                if (!items.length) log.show(true);
                window.showErrorMessage('Virel: ' + message.split('\n')[0]);
            }
        } finally {
            if (current()) pending.delete(doc);
        }
    }

    context.subscriptions.push(log, diagnostics,
        workspace.onDidCloseTextDocument(reset),
        workspace.onDidChangeTextDocument(e => { if (supported(e.document)) reset(e.document); }),
        workspace.onDidSaveTextDocument(doc => check(doc, false, true)),
        commands.registerCommand('virel.check', () => check(window.activeTextEditor?.document, false)),
        commands.registerCommand('virel.build', () => check(window.activeTextEditor?.document, true)),
        languages.registerCompletionItemProvider('virel', {
            provideCompletionItems(doc, pos) {
                const prefix = doc.lineAt(pos.line).text.slice(0, pos.character);
                const match = /(?:^|[^\p{L}\p{N}_.])([a-zA-Z]+)\.\w*$/u.exec(prefix);
                if (match) {
                    const list = Object.hasOwn(members, match[1]) ? members[match[1]] : [];
                    return list.map(name => new vscode.CompletionItem(name, vscode.CompletionItemKind.Method));
                }
                return Object.keys(members).map(name => new vscode.CompletionItem(name, vscode.CompletionItemKind.Module));
            }
        }, '.'));
}
module.exports = {activate};
