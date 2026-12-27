import java.io.*;

class Editor {
    public static void main(String[] args) throws Exception {
        Terminal terminal=new Terminal();
        Workspace workspace=new Workspace();
        CompilerService compiler=new CompilerService();
        if(args.length==0)workspace.open("main.vir");
        for(String file:args)workspace.open(file);
        terminal.print("Virel Edit | help");
        while(true){
            Document d=workspace.current();
            String line=terminal.read(d.path.getFileName()+(d.dirty()?"*":"")+"> ");
            if(line==null){
                if(workspace.dirty()){terminal.print("EOF with unsaved changes");System.exit(1);}
                return;
            }
            String[] parts=line.split(" ",2);
            String cmd=parts[0],arg=parts.length==2?parts[1]:"";
            try {
                switch(cmd){
                    case "help" -> terminal.print("open PATH | files | use N | list | append TEXT | insert N TEXT | set N TEXT | delete N | undo | redo | save | parse | build | quit | quit!");
                    case "open" -> workspace.open(arg);
                    case "files" -> workspace.list(terminal);
                    case "use" -> workspace.select(Integer.parseInt(arg));
                    case "list" -> d.show(terminal);
                    case "append" -> d.edit(cmd,0,arg);
                    case "set","insert","delete" -> {
                        String[] fields=arg.split(" ",2);
                        d.edit(cmd,Integer.parseInt(fields[0]),fields.length==2?fields[1]:"");
                    }
                    case "undo","redo" -> d.history(cmd.equals("undo"));
                    case "save" -> {d.save();terminal.print("saved "+d.path);}
                    case "parse","build" -> {
                        if(workspace.dirty())throw new IOException("save all modified documents first");
                        compiler.run(d,cmd.equals("build"),terminal);
                    }
                    case "quit" -> {
                        if(!workspace.dirty())return;
                        terminal.print("unsaved changes | save or quit!");
                    }
                    case "quit!" -> {return;}
                    default -> terminal.print("unknown command | help");
                }
            } catch(IOException|IllegalArgumentException ex){terminal.print("error | "+ex.getMessage());}
        }
    }
}
