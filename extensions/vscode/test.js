'use strict';
// Exercise registered callbacks with the real compiler and a small VS Code API stub.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const Module = require('node:module');
const root = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'virel test '));
const file = path.join(root, 'program test.vir');
const commands = {};
let problems, provider, saved;
class Position {
    constructor(line, character) { Object.assign(this, {line, character}); }
    translate(l,c) { return new Position(this.line+l,this.character+c); }
}
const doc = {languageId:'virel', uri:{scheme:'file', fsPath:file}, validatePosition:p=>p,
    getWordRangeAtPosition:()=>undefined, lineAt:()=>({text:'io.'})};
const api = {
    Position, Range:class {}, Diagnostic:class { constructor(range,message){this.message=message;} },
    DiagnosticSeverity:{Error:0}, CompletionItem:class { constructor(label){this.label=label;} },
    CompletionItemKind:{Method:1,Module:2},
    workspace:{isTrusted:false, getWorkspaceFolder:()=>undefined,
        getConfiguration:()=>({get:(key,d)=>key==='compilerPath'?path.resolve(__dirname,'../../virelc'):d}),
        onDidCloseTextDocument(){}, onDidChangeTextDocument(){}, onDidSaveTextDocument(fn){saved=fn;}},
    commands:{registerCommand:(id,fn)=>commands[id]=fn},
    languages:{
        createDiagnosticCollection:()=>({delete(){problems=[];},set(uri,items){problems=items;}}),
        registerCompletionItemProvider:(id,p)=>provider=p
    },
    window:{activeTextEditor:{document:doc},createOutputChannel:()=>({appendLine(){},show(){}}),
        showInformationMessage(){},showErrorMessage(){}}
};
async function test(){
    for (const file of ['package','language','snippets','members','virel.tmLanguage']) require('./'+file+'.json');
    const original=Module._load;
    Module._load=function(name,...args){return name==='vscode'?api:original.call(this,name,...args);};
    try { require('./extension').activate({subscriptions:[]}); } finally { Module._load=original; }
    assert(provider.provideCompletionItems(doc,new Position(0,3)).some(i=>i.label==='println'));
    fs.writeFileSync(file,'a=)');
    await saved(doc);
    assert.equal(problems,undefined);
    api.workspace.isTrusted=true;
    await saved(doc);
    assert.match(problems[0].message,/expected expression/);
    fs.writeFileSync(file,'io.println("猫")');
    await commands['virel.check']();
    assert.deepEqual(problems,[]);
    await commands['virel.build']();
    const dir=path.join(root,'build');
    const elf=fs.readFileSync(path.join(dir,fs.readdirSync(dir)[0],'program test.vir.elf'));
    assert.equal(elf.readUInt16LE(18),183);
    console.log('Compiler, trust, diagnostics, completions and ELF passed');
}
test().finally(()=>fs.rmSync(root,{recursive:true,force:true})).catch(e=>{console.error(e);process.exitCode=1;});
